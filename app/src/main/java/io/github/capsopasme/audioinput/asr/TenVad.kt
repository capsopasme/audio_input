/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 capsopasme
 */
package io.github.capsopasme.audioinput.asr

/**
 * TEN VAD (https://github.com/TEN-framework/ten-vad): a small frame-level voice activity detector
 * that scores every 16 ms hop of 16 kHz int16 audio. Its probabilities rise within one or two
 * hops of a speech onset and drop as soon as speech stops, so sentence starts and ends are found
 * sooner and more precisely than with Silero's 32 ms windows, and it costs less CPU.
 *
 * Wraps the official prebuilt libten_vad.so through libten_vad_jni.so (app/src/main/cpp). Not
 * thread safe: only used on the recognizer's worker thread.
 */
class TenVad private constructor(private var handle: Long) : AutoCloseable {

    /**
     * Scores [frames] consecutive hops of [pcm] starting at [offset] and writes one speech
     * probability (0..1) per hop to [probs].
     *
     * @return the number of hops scored (at most [MAX_FRAMES_PER_CALL])
     * @throws IllegalStateException if TEN VAD failed or the instance is closed
     */
    fun process(pcm: ShortArray, offset: Int, frames: Int, probs: FloatArray): Int {
        check(handle != 0L) { "TEN VAD is closed" }
        val n = nativeProcess(handle, HOP, pcm, offset, frames, probs)
        check(n >= 0) { "TEN VAD failed to process audio" }
        return n
    }

    /**
     * Forgets all audio seen so far. TEN VAD has no reset call: its recurrent state, pitch
     * tracker and filter history are only cleared by creating a new instance (cheap: no model
     * file is read, the network is compiled into the library).
     */
    fun reset() {
        val fresh = nativeCreate(HOP, THRESHOLD)
        check(fresh != 0L) { "Cannot create TEN VAD" }
        if (handle != 0L) nativeDestroy(handle)
        handle = fresh
    }

    override fun close() {
        if (handle != 0L) {
            nativeDestroy(handle)
            handle = 0L
        }
    }

    companion object {
        /** samples per frame: 16 ms at 16 kHz, the hop TEN VAD is tuned for */
        const val HOP = 256

        /** see ten_vad_jni.c */
        const val MAX_FRAMES_PER_CALL = 64

        /** only used for TEN VAD's own flag output, which is ignored: [VadSegmenter] decides */
        private const val THRESHOLD = 0.5f

        init {
            // libten_vad_jni.so links against libten_vad.so; loading it first keeps that working
            // even where the linker wouldn't search the app's library directory by itself
            System.loadLibrary("ten_vad")
            System.loadLibrary("ten_vad_jni")
        }

        fun create(): TenVad {
            val h = nativeCreate(HOP, THRESHOLD)
            if (h == 0L) throw VoiceEngine.EngineException("Cannot create TEN VAD")
            return TenVad(h)
        }

        val version: String
            get() = nativeVersion()

        // public: JNI binds them by name, and Kotlin mangles the names of internal members
        @JvmStatic
        external fun nativeCreate(hop: Int, threshold: Float): Long

        @JvmStatic
        external fun nativeDestroy(handle: Long)

        @JvmStatic
        external fun nativeProcess(
            handle: Long, hop: Int, pcm: ShortArray, offset: Int, frames: Int, probs: FloatArray,
        ): Int

        @JvmStatic
        external fun nativeVersion(): String
    }
}
