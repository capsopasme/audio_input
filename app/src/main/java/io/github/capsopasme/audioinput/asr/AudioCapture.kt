/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 capsopasme and Fcitx5 for Android Contributors
 */
package io.github.capsopasme.audioinput.asr

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import android.os.SystemClock
import android.util.Log
import kotlin.math.sqrt

/**
 * Captures 16 kHz mono microphone audio on a background thread.
 *
 * Recording happens in the input method process on purpose: while the keyboard is visible the
 * system binds it like a foreground app, which is what grants microphone access. The `:voice`
 * process never has that.
 *
 * Every [start] gets its own worker with its own running flag: a quick stop() + start() can never
 * leave two threads feeding the same session, and the old thread's cleanup can never stop the new
 * one. The new thread only opens the microphone once the old one has released it, so two
 * AudioRecords never overlap. Callbacks run on the capture thread and carry the token passed to
 * [start], so the receiver can tell which recording a chunk belongs to.
 */
class AudioCapture(private val listener: Listener) {

    interface Listener {
        /** @param pcm 16 bit samples, @param rms level of the chunk in [0, 1] */
        fun onAudio(pcm: ShortArray, rms: Float, token: Int)

        fun onCaptureFailed(e: Throwable, token: Int)

        /**
         * Only digital silence arrives: the microphone is muted by the system privacy toggle, or
         * another app (a phone call, a recorder) has it and Android silences everyone else.
         * Called again with false once real audio comes back.
         */
        fun onSilentInput(silent: Boolean, token: Int)
    }

    private class Worker(
        /** the capture thread before this one, to wait for; cleared once it has ended */
        @Volatile var previous: Thread?,
    ) {
        @Volatile
        var running = true

        /** set by [requestStop], invoked on the capture thread after the last [Listener.onAudio] */
        private var onStopped: (() -> Unit)? = null
        private var finished = false

        /**
         * Hand-over between [stop] and the capture thread ending, under one lock: either the
         * thread is still going and will invoke [callback], or it has already finished and the
         * caller is told so. Without it a thread ending on its own (a failed read) could miss a
         * callback set at the same moment, and whoever waits for it would wait forever.
         *
         * @return false if the capture thread has already finished; [callback] is not invoked then
         */
        @Synchronized
        fun requestStop(callback: (() -> Unit)?): Boolean {
            running = false
            if (finished) return false
            onStopped = callback
            return true
        }

        /** capture thread, once at the very end; @return the callback to invoke, if any */
        @Synchronized
        fun finish(): (() -> Unit)? {
            finished = true
            running = false
            return onStopped
        }
    }

    @Volatile
    private var current: Worker? = null

    /** the most recently started capture thread, possibly still releasing its AudioRecord */
    private var lastThread: Thread? = null

    val isRunning get() = current?.running == true

    /** @return false if the microphone permission is missing; other failures are reported async */
    fun start(context: Context, token: Int): Boolean {
        if (isRunning) return true
        if (!hasPermission(context)) return false
        val worker = Worker(previous = lastThread)
        current = worker
        lastThread = Thread({ run(worker, token) }, "voice-capture").apply { start() }
        return true
    }

    @SuppressLint("MissingPermission")
    private fun open(): AudioRecord {
        val rate = VoiceProtocol.SAMPLE_RATE
        val minBuf = AudioRecord.getMinBufferSize(
            rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) throw IllegalStateException("AudioRecord.getMinBufferSize=$minBuf")
        // ~0.5 s of headroom, so a busy moment on the device doesn't drop audio
        val bufferBytes = maxOf(minBuf * 2, rate)
        var lastError: Exception? = null
        // VOICE_RECOGNITION: no echo cancellation / AGC tuned for calls, which is what ASR wants.
        // Plain MIC as a fallback for audio HALs that don't offer it.
        for (source in intArrayOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)) {
            val record = try {
                AudioRecord(source, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufferBytes)
            } catch (e: Exception) {
                lastError = e
                continue
            }
            if (record.state == AudioRecord.STATE_INITIALIZED) return record
            record.release()
            lastError = IllegalStateException("AudioRecord not initialized (source $source)")
        }
        throw lastError ?: IllegalStateException("AudioRecord not initialized")
    }

    private fun startRecording(record: AudioRecord) {
        record.startRecording()
        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            throw IllegalStateException("AudioRecord failed to start (microphone busy?)")
        }
    }

    private fun release(record: AudioRecord?) {
        record ?: return
        try {
            record.stop()
        } catch (_: IllegalStateException) {
        }
        record.release()
    }

    private fun run(worker: Worker, token: Int) {
        // enough for the 0.5 s AudioRecord buffer; EAS can keep the thread on a little core
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        // 96 ms = 6 VAD frames of 256 samples: the recognizer scores whole chunks in one call
        val chunk = ShortArray(CHUNK_SAMPLES)
        var record: AudioRecord? = null
        var reopened = 0
        var healthySince = 0L
        var emptyReads = 0
        var zeroRun = 0
        var reportedSilent = false
        try {
            // the previous recording ends within one read (<= 96 ms) after its stop()
            worker.previous?.join(PREVIOUS_RELEASE_WAIT_MS)
            // no chain of finished threads kept alive through the workers
            worker.previous = null
            // Stopped meanwhile: never light the privacy indicator for nothing. (No return here:
            // the stop callback after the finally block must still run.)
            if (worker.running) {
                record = open()
                if (worker.running) {
                    startRecording(record)
                    healthySince = SystemClock.elapsedRealtime()
                }
            }
            while (worker.running) {
                val n = record!!.read(chunk, 0, chunk.size)
                if (n == AudioRecord.ERROR_DEAD_OBJECT && worker.running) {
                    // the audio server restarted or the input route changed (a headset was
                    // plugged in): the old record is dead, a new one works. Not in a tight
                    // loop: the server may need a moment, and a few route changes spread over a
                    // long session are fine.
                    if (SystemClock.elapsedRealtime() - healthySince >= HEALTHY_RESET_MS) reopened = 0
                    if (reopened >= REOPEN_BACKOFF_MS.size) throw IllegalStateException("AudioRecord keeps dying")
                    Log.w(TAG, "AudioRecord died, reopening")
                    release(record)
                    record = null
                    Thread.sleep(REOPEN_BACKOFF_MS[reopened++])
                    if (!worker.running) break
                    record = open()
                    startRecording(record)
                    healthySince = SystemClock.elapsedRealtime()
                    continue
                }
                if (n < 0) throw IllegalStateException("AudioRecord.read=$n")
                if (n == 0) {
                    // a blocking read should never return 0; don't spin the CPU if it does
                    if (++emptyReads > 20) throw IllegalStateException("AudioRecord returns no data")
                    Thread.sleep(10)
                    continue
                }
                emptyReads = 0
                val pcm = chunk.copyOf(n)
                var sumSq = 0L
                var allZero = true
                for (s in pcm) {
                    val v = s.toInt()
                    if (v != 0) allZero = false
                    sumSq += v * v
                }
                if (allZero) {
                    zeroRun += n
                    if (!reportedSilent && zeroRun >= SILENT_SAMPLES) {
                        reportedSilent = true
                        listener.onSilentInput(true, token)
                    }
                } else {
                    zeroRun = 0
                    if (reportedSilent) {
                        reportedSilent = false
                        listener.onSilentInput(false, token)
                    }
                }
                // also deliver the chunk read right after stop(): it is the tail of the speech
                listener.onAudio(pcm, (sqrt(sumSq.toDouble() / n) / 32768.0).toFloat(), token)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "capture failed", e)
            if (worker.running) listener.onCaptureFailed(e, token)
        } finally {
            worker.running = false
            release(record)
            if (current === worker) current = null
        }
        // non-null only if stop() was called; runs even if the last read failed
        worker.finish()?.invoke()
    }

    /**
     * Asynchronous: the capture thread finishes its current read (<= 96 ms), delivers it,
     * releases the microphone and then calls [onStopped] on the capture thread.
     *
     * @return false if nothing was being captured (or the capture thread had just ended by
     * itself), [onStopped] will not be called then
     */
    fun stop(onStopped: (() -> Unit)? = null): Boolean {
        val w = current ?: return false
        current = null
        return w.requestStop(onStopped)
    }

    companion object {
        private const val TAG = "AudioCapture"

        /** samples per read: 96 ms, a whole number of TEN VAD hops */
        const val CHUNK_SAMPLES = TenVad.HOP * 6

        /** pauses before reopening a dead AudioRecord; more failures in a row end the capture */
        private val REOPEN_BACKOFF_MS = longArrayOf(100, 250, 500)

        /** a record that worked this long starts with a fresh set of reopen attempts */
        private const val HEALTHY_RESET_MS = 5_000L

        private const val PREVIOUS_RELEASE_WAIT_MS = 500L

        /** 1.5 s of exact zeros never happens with a working microphone (there is always noise) */
        private const val SILENT_SAMPLES = VoiceProtocol.SAMPLE_RATE * 3 / 2

        fun hasPermission(context: Context) =
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }
}
