/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 capsopasme and Fcitx5 for Android Contributors
 */
package io.github.capsopasme.audioinput.asr

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.os.SystemClock
import android.util.Log
import io.github.capsopasme.audioinput.R
import java.io.File
import io.github.capsopasme.audioinput.asr.VoiceProtocol as P

/**
 * Runs VAD + offline ASR in the isolated `:voice` process.
 *
 * Audio is captured by the input method process and streamed here in small chunks. TEN VAD
 * scores every 16 ms and [VadSegmenter] cuts sentences: every finished sentence is decoded once
 * and sent back as [P.EVT_FINAL]; while the user is still speaking, the current sentence is
 * re-decoded now and then and sent as [P.EVT_PARTIAL] (simulated streaming).
 *
 * No foreground service, no wake lock: the process only runs while the keyboard is bound to it,
 * and is a cached (frozen) process otherwise.
 */
class VoiceRecognitionService : Service() {

    private lateinit var worker: Handler

    /** messages go straight to the worker thread, no hop through this process's main thread */
    private val incoming by lazy(LazyThreadSafetyMode.NONE) { Messenger(worker) }

    override fun onCreate() {
        super.onCreate()
        worker = Handler(workerLooper) { msg ->
            try {
                handleWork(msg)
            } catch (e: Throwable) {
                Log.e(TAG, "worker error", e)
                reply(msg.replyTo ?: session?.replyTo, P.EVT_ERROR, msg.arg1) {
                    putString(P.KEY_MESSAGE, e.localizedMessage ?: e.javaClass.simpleName)
                }
                resetSession()
            }
            true
        }
    }

    override fun onBind(intent: Intent?): IBinder = incoming.binder

    override fun onUnbind(intent: Intent?): Boolean {
        worker.post { resetSession() }
        return false
    }

    override fun onDestroy() {
        // Queued behind every message this instance received: a new instance is only created,
        // and can only be sent anything, after this has returned.
        worker.post {
            resetSession()
            // Keep small engines: once unbound this process is cached and frozen by the system, so
            // the loaded model costs no CPU and no power, and lmkd reclaims it when memory is
            // actually needed. Large ones (Qwen3-ASR, ~1 GB resident) would push a lot of other
            // apps out of the cache instead; they are released and preloaded again next time.
            if (cachedEngine?.key?.model?.keepLoadedWhenIdle == false) releaseEngine()
        }
        // the worker thread is process-wide, see [workerLooper]
        super.onDestroy()
    }

    // No onTrimMemory: since Android 14 a cached process only ever gets TRIM_MEMORY_BACKGROUND,
    // which is exactly the state in which the small models are meant to stay loaded (see
    // onDestroy). Under real memory pressure lmkd kills the whole cached process instead.

    // ---------------------------------------------------------------------------------------------
    // worker thread state

    private class Session(
        val id: Int,
        val replyTo: Messenger?,
        val partial: Boolean,
        val segmenter: VadSegmenter,
        /** end the session after this much audio without a recognized sentence, 0 = never */
        val idleStopSamples: Int,
        /** gives way to any other session, see [P.KEY_LOW_PRIORITY] */
        val lowPriority: Boolean,
    ) {
        val buffer = PcmBuffer()

        /** samples in [buffer] already scored by the VAD and given to [segmenter] */
        var fed = 0

        /**
         * Stream position of [buffer]'s first sample: everything dropped so far. Stream positions
         * count samples since the session started; VAD frame f starts at f * [TenVad.HOP].
         */
        var base = 0

        /** stream position up to which audio has been handed to the recognizer as a sentence */
        var emittedUpTo = 0
        var lastPartialAt = 0L
        var lastPartialText = ""

        /** stream position when the last partial was decoded */
        var lastPartialPos = 0

        /** cost of the last partial decode, used to throttle partials */
        var lastPartialCost = 0L

        /**
         * Audio received since the session started or since the last sentence that produced
         * text. Counted in audio time, so a slow model load doesn't count, and not reset by
         * VAD alone: steady background noise that VAD takes for speech (and that decodes to
         * nothing) must not keep the microphone open forever.
         */
        var samplesWithoutText = 0

        val probs = FloatArray(TenVad.MAX_FRAMES_PER_CALL)

        val position: Int
            get() = base + fed
    }

    private var session: Session? = null

    /**
     * A low-priority session (live captions) that gave way to the current one: its reply target
     * and id, told with [P.EVT_PREEMPT_ENDED] a moment after no session runs any more.
     */
    private var waiting: Pair<Messenger, Int>? = null

    private val waitingNotice = Runnable {
        // still busy (or busy again): told when that session ends
        if (session != null) return@Runnable
        val (to, id) = waiting ?: return@Runnable
        waiting = null
        reply(to, P.EVT_PREEMPT_ENDED, id)
    }

    /**
     * Called whenever a session ends. Waits a little: the keyboard often starts the next session
     * right away (tap the microphone again), captions shouldn't start and stop in between.
     */
    private fun scheduleWaitingNotice() {
        if (waiting == null) return
        worker.removeCallbacks(waitingNotice)
        worker.postDelayed(waitingNotice, WAITING_NOTICE_DELAY_MS)
    }

    private fun handleWork(msg: Message) {
        when (msg.what) {
            P.MSG_START -> start(msg)
            P.MSG_AUDIO -> audio(msg)
            P.MSG_STOP -> stop(msg.arg1, cancel = false)
            P.MSG_CANCEL -> stop(msg.arg1, cancel = true)
            P.MSG_SELF_TEST -> selfTest(msg)
            P.MSG_PRELOAD -> preload(msg)
        }
    }

    private fun parseKey(data: Bundle): VoiceEngine.Key = VoiceEngine.Key(
        SpeechModel.fromName(data.getString(P.KEY_MODEL))
            ?: throw IllegalArgumentException("Unknown model ${data.getString(P.KEY_MODEL)}"),
        SpeechLanguage.fromName(data.getString(P.KEY_LANGUAGE)),
        data.getBoolean(P.KEY_ITN, true),
    )

    /**
     * @param forceQnn retry the NPU even if its last initialization crashed the process, and
     * replace a CPU engine that was loaded as a fallback for it
     * @param avoidQnn use the CPU fallback instead of a loaded NPU engine
     */
    private fun ensureEngine(
        key: VoiceEngine.Key,
        replyTo: Messenger?,
        id: Int,
        forceQnn: Boolean = false,
        avoidQnn: Boolean = false,
    ): VoiceEngine {
        cachedEngine?.let {
            val wrongBackend = (forceQnn && it.isFallback) ||
                    (avoidQnn && !forceQnn && it.model.isQnn)
            if (it.key == key && !wrongBackend) return it
        }
        reply(replyTo, P.EVT_LOADING, id)
        releaseEngine()
        return VoiceEngine.create(this, key, forceQnn, avoidQnn).also { cachedEngine = it }
    }

    /** the process-wide VAD, with no memory of earlier audio */
    private fun freshVad(): TenVad {
        val v = vad
        if (v == null) {
            return TenVad.create().also {
                vad = it
                Log.i(TAG, "TEN VAD ${TenVad.version}")
            }
        }
        v.reset()
        return v
    }

    /** warm up the model while the panel is open but nobody is talking yet */
    private fun preload(msg: Message) {
        // a running session already has its engine; never swap it out from under it
        if (session != null) return
        val key = parseKey(msg.data)
        val t0 = SystemClock.elapsedRealtime()
        ensureEngine(key, null, 0, avoidQnn = msg.data.getBoolean(P.KEY_AVOID_QNN))
        if (vad == null) freshVad()
        Log.d(TAG, "preload $key done in ${SystemClock.elapsedRealtime() - t0}ms")
    }

    private fun start(msg: Message) {
        val data = msg.data
        val key = parseKey(data)
        val silenceMs = data.getInt(P.KEY_SILENCE_MS, 600).coerceIn(MIN_SILENCE_MS, MAX_SILENCE_MS)
        val lowPriority = data.getBoolean(P.KEY_LOW_PRIORITY, false)
        val running = session
        if (lowPriority && running != null && running.replyTo != msg.replyTo) {
            // someone else (the keyboard) is dictating: captions wait until it is done
            msg.replyTo?.let { waiting = it to msg.arg1 }
            reply(msg.replyTo, P.EVT_ERROR, msg.arg1) {
                putString(P.KEY_MESSAGE, getString(R.string.error_interrupted))
                putString(P.KEY_REASON, P.REASON_PREEMPTED)
            }
            return
        }
        if (lowPriority && waiting?.first == msg.replyTo) waiting = null
        preemptSession(msg.arg1, msg.replyTo)
        resetSession()
        val engine = ensureEngine(key, msg.replyTo, msg.arg1, avoidQnn = data.getBoolean(P.KEY_AVOID_QNN))
        freshVad()
        // the engine's own model: differs from key.model when the NPU fell back to the CPU
        val model = engine.model
        session = Session(
            msg.arg1, msg.replyTo,
            partial = data.getBoolean(P.KEY_PARTIAL, true) && model.fastEnoughForPartial,
            segmenter = newSegmenter(model, silenceMs, data.getInt(P.KEY_MAX_SEGMENT_MS, 0)),
            idleStopSamples = (data.getInt(P.KEY_IDLE_STOP_MS, 0).coerceAtLeast(0).toLong() *
                    P.SAMPLE_RATE / 1000).toInt(),
            lowPriority = lowPriority,
        )
        reply(msg.replyTo, P.EVT_READY, msg.arg1) {
            putString(P.KEY_BACKEND, engine.backendName)
            putBoolean(P.KEY_FALLBACK, engine.isFallback)
            putLong(P.KEY_LOAD_MS, engine.loadMillis)
        }
    }

    private fun audio(msg: Message) {
        val s = session ?: return
        if (s.id != msg.arg1) return
        val pcm16 = msg.data.getShortArray(P.KEY_PCM16) ?: return
        val engine = cachedEngine ?: return
        val vad = vad ?: return
        s.buffer.append(pcm16)

        // one JNI call scores every whole hop of the chunk (6 for the keyboard's 96 ms chunks)
        while (s.buffer.size - s.fed >= TenVad.HOP) {
            val frames = minOf((s.buffer.size - s.fed) / TenVad.HOP, TenVad.MAX_FRAMES_PER_CALL)
            val n = vad.process(s.buffer.array, s.buffer.offsetOf(s.fed), frames, s.probs)
            for (j in 0 until n) {
                s.fed += TenVad.HOP
                s.samplesWithoutText += TenVad.HOP
                val wasInSpeech = s.segmenter.inSpeech
                s.segmenter.accept(s.probs[j])?.let { finishSentence(s, engine, it) }
                if (!wasInSpeech && s.segmenter.inSpeech) {
                    s.lastPartialAt = 0L
                    s.lastPartialPos = s.position
                }
                if (s.idleStopSamples > 0 && !s.segmenter.inSpeech &&
                    s.samplesWithoutText >= s.idleStopSamples
                ) {
                    // Nobody has said anything for a while: release the microphone instead of
                    // recording (and running VAD) until the keyboard is closed. Checked per
                    // frame, so that it also catches the short gap after a force-cut of endless
                    // noise.
                    Log.d(TAG, "no speech for ${s.samplesWithoutText / P.SAMPLE_RATE}s, stopping")
                    stop(s.id, cancel = false, autoStopped = true)
                    return
                }
            }
        }

        val seg = s.segmenter
        if (!seg.inSpeech) {
            if (s.fed > KEEP_WHEN_SILENT * 2) {
                // nobody is talking: drop old audio, keep a short tail for the lead-in
                drop(s, s.fed - KEEP_WHEN_SILENT)
            }
            return
        }
        // Every partial re-decodes the whole sentence so far (on the NPU always a full 20 s
        // graph), so keep them rare: only while someone is actually talking (not in the silence
        // that ends a sentence: its final decode follows right away), after a little speech,
        // at least 3x the last decode time apart, with some new audio, and never while falling
        // behind.
        if (!s.partial || !seg.voicedNow || seg.voicedSoFar < PARTIAL_MIN_VOICED_FRAMES) return
        val now = SystemClock.elapsedRealtime()
        // a low-priority session (the assistant's captions, possibly running for an hour) refreshes
        // its partials half as often: readable all the same, half the decodes
        val interval = maxOf(if (s.lowPriority) PARTIAL_INTERVAL_LOW_MS else PARTIAL_INTERVAL_MS, s.lastPartialCost * 3)
        if (now - s.lastPartialAt < interval ||
            s.position - s.lastPartialPos < PARTIAL_MIN_NEW_AUDIO ||
            worker.hasMessages(P.MSG_AUDIO)
        ) return
        s.lastPartialPos = s.position
        val from = maxOf(seg.startFrame * TenVad.HOP - LEAD_IN, s.emittedUpTo, s.base) - s.base
        val text = engine.recognize(s.buffer.toFloats(from, s.fed))
        s.lastPartialAt = SystemClock.elapsedRealtime()
        s.lastPartialCost = s.lastPartialAt - now
        if (text.isNotEmpty() && text != s.lastPartialText) {
            s.lastPartialText = text
            reply(s.replyTo, P.EVT_PARTIAL, s.id) { putString(P.KEY_TEXT, text) }
        }
    }

    /** decodes a sentence the segmenter has finished and forgets the audio before it */
    private fun finishSentence(s: Session, engine: VoiceEngine, segment: VadSegmenter.Segment) {
        val start = segment.startFrame * TenVad.HOP
        val end = segment.endFrame * TenVad.HOP
        var text = ""
        if (!segment.discarded) {
            val samples = withMargins(s, start, end, segment.forced, engine.model)
            if (samples.isNotEmpty()) {
                val t0 = SystemClock.elapsedRealtime()
                val r = engine.recognizeDetailed(samples)
                text = r.text
                val cost = SystemClock.elapsedRealtime() - t0
                // never log the recognized text itself: logcat is readable by other tools
                Log.d(TAG, "sentence ${samples.size} samples${if (segment.forced) " (cut)" else ""}" +
                        " -> ${text.length} chars in ${cost}ms")
                if (text.isNotEmpty()) {
                    s.samplesWithoutText = 0
                    reply(s.replyTo, P.EVT_FINAL, s.id) {
                        putString(P.KEY_TEXT, text)
                        putString(P.KEY_LANG, r.lang)
                        putString(P.KEY_EVENT, r.event)
                        putLong(P.KEY_DECODE_MS, cost)
                    }
                }
            }
        }
        if (text.isEmpty() && s.lastPartialText.isNotEmpty()) {
            // the preview turned out to be nothing (noise): take it off the screen
            reply(s.replyTo, P.EVT_PARTIAL, s.id) { putString(P.KEY_TEXT, "") }
        }
        s.lastPartialText = ""
        s.lastPartialCost = 0L
        s.lastPartialAt = 0L
        s.lastPartialPos = s.position
        // everything fed so far belongs to that sentence (or to the rest of a cut one, which
        // never reaches back before emittedUpTo), except a short tail kept as lead-in for the next
        drop(s, s.fed - KEEP_WHEN_SILENT)
    }

    private fun drop(s: Session, samples: Int) {
        val n = samples.coerceIn(0, s.fed)
        if (n == 0) return
        s.buffer.dropFront(n)
        s.fed -= n
        s.base += n
    }

    /**
     * The sentence [start, end) (stream positions) plus a little audio around it.
     *
     * VAD places the start at the first frame that clearly scores as speech; soft onsets (打, 给,
     * 播, s / sh / h …) begin a little before that, and soft endings fade out after the end, so a
     * short lead-in and trail keep the first and last syllable intact. Audio already handed to the
     * recognizer (the first part of a cut sentence) is never repeated, and a cut sentence gets no
     * trail, so the rest of it starts exactly where it stopped.
     */
    private fun withMargins(s: Session, start: Int, end: Int, forced: Boolean, model: SpeechModel): FloatArray {
        val earliest = maxOf(s.emittedUpTo, s.base)
        val bufferEnd = s.base + s.buffer.size
        val from = start.coerceIn(earliest, bufferEnd)
        val to = end.coerceIn(from, bufferEnd)
        if (to <= from) return FloatArray(0)
        val limit = (model.maxSegmentSeconds * P.SAMPLE_RATE).toInt() + MARGIN_LIMIT
        var pre = minOf(LEAD_IN, from - earliest)
        var post = if (forced) 0 else minOf(TRAIL, bufferEnd - to)
        val over = (to - from) + pre + post - limit
        if (over > 0) {
            val cutPost = minOf(post, over)
            post -= cutPost
            pre = (pre - (over - cutPost)).coerceAtLeast(0)
        }
        s.emittedUpTo = to + post
        return s.buffer.toFloats(from - pre - s.base, to + post - s.base)
    }

    private fun stop(id: Int, cancel: Boolean, autoStopped: Boolean = false) {
        val s = session ?: return
        if (s.id != id) return
        val engine = cachedEngine
        if (!cancel && engine != null) {
            // force the trailing speech out; the trail adds the last partial hop
            s.segmenter.flush()?.let { finishSentence(s, engine, it) }
        }
        reply(s.replyTo, P.EVT_DONE, s.id) {
            if (autoStopped) putBoolean(P.KEY_AUTO_STOPPED, true)
        }
        session = null
        scheduleWaitingNotice()
    }

    private fun resetSession() {
        session = null
        scheduleWaitingNotice()
    }

    /**
     * Only one session at a time: if another client (e.g. the self test in settings while the
     * keyboard is listening) takes over, tell the old one, so it stops its microphone instead
     * of streaming audio that is silently ignored.
     */
    private fun preemptSession(newId: Int, newReplyTo: Messenger?) {
        val old = session ?: return
        if (old.id == newId && old.replyTo == newReplyTo) return
        // a low-priority session from another client is told when it may start again
        if (old.lowPriority && old.replyTo != newReplyTo) old.replyTo?.let { waiting = it to old.id }
        reply(old.replyTo, P.EVT_ERROR, old.id) {
            putString(P.KEY_MESSAGE, getString(R.string.error_interrupted))
            if (old.lowPriority) putString(P.KEY_REASON, P.REASON_PREEMPTED)
        }
    }

    private fun selfTest(msg: Message) {
        val key = parseKey(msg.data)
        preemptSession(msg.arg1, msg.replyTo)
        resetSession()
        val engine = ensureEngine(
            key, msg.replyTo, msg.arg1, forceQnn = msg.data.getBoolean(P.KEY_FORCE_QNN, false)
        )
        val wav = File(ModelPaths.modelDir(this, engine.model), engine.model.testWav)
        val samples = if (wav.isFile) WavReader.readMono16k(wav) else null
        if (samples == null) {
            reply(msg.replyTo, P.EVT_ERROR, msg.arg1) {
                putString(P.KEY_MESSAGE, getString(R.string.error_no_test_wav))
            }
            return
        }
        // first run warms up, second one is measured
        engine.recognize(samples)
        val t0 = SystemClock.elapsedRealtime()
        val text = engine.recognize(samples)
        val cost = SystemClock.elapsedRealtime() - t0
        reply(msg.replyTo, P.EVT_TEST_RESULT, msg.arg1) {
            putString(P.KEY_TEXT, text)
            putString(P.KEY_BACKEND, engine.backendName)
            putLong(P.KEY_LOAD_MS, engine.loadMillis)
            putLong(P.KEY_DECODE_MS, cost)
            putLong(P.KEY_AUDIO_MS, samples.size * 1000L / P.SAMPLE_RATE)
        }
    }

    private inline fun reply(to: Messenger?, what: Int, id: Int, fill: Bundle.() -> Unit = {}) {
        to ?: return
        val m = Message.obtain(null, what, id, 0)
        m.data = Bundle().apply(fill)
        try {
            to.send(m)
        } catch (e: RemoteException) {
            Log.w(TAG, "client gone", e)
            if (session?.replyTo == to) resetSession()
        }
    }

    companion object {
        private const val TAG = "VoiceRecognition"

        /** speech starts at this TEN VAD probability… */
        private const val VAD_ONSET = 0.5f

        /**
         * …and ends after the minimum silence below this one. Tuned on TEN VAD's labelled test
         * set: TEN VAD scores a lot of non-speech in 0.35..0.5, so Silero's usual 0.35 merged a
         * third of the sentence boundaries; 0.4 halves that and still never cut a sentence early.
         */
        private const val VAD_OFFSET = 0.4f

        /** a sentence needs this much clear speech, shorter blips (clicks, coughs) are dropped */
        private const val MIN_SPEECH_MS = 128

        /** past maxSegmentSeconds - 4 s, a pause this short ends a long sentence */
        private const val SHORT_SILENCE_MS = 96
        private const val MIN_SILENCE_MS = 100

        /** the shortest sentence limit a client may ask for ([P.KEY_MAX_SEGMENT_MS]) */
        private const val MIN_MAX_SEGMENT_S = 4f

        /** a session that gave way is told this long after the other one ended */
        private const val WAITING_NOTICE_DELAY_MS = 1500L
        private const val MAX_SILENCE_MS = 5000

        /**
         * Audio kept while nobody speaks: [LEAD_IN] plus slack. TEN VAD has no look-back (unlike
         * Silero's minSpeechDuration), a sentence starts at the frame it is detected in.
         */
        private const val KEEP_WHEN_SILENT = P.SAMPLE_RATE * 6 / 10

        /** extra audio before / after each sentence, see [withMargins] */
        private const val LEAD_IN = P.SAMPLE_RATE * 3 / 10
        private const val TRAIL = P.SAMPLE_RATE * 2 / 10

        /** how far margins may take a segment past maxSegmentSeconds (QNN window is 20 s, cut at 19) */
        private const val MARGIN_LIMIT = P.SAMPLE_RATE / 2
        private const val PARTIAL_INTERVAL_MS = 500L
        private const val PARTIAL_INTERVAL_LOW_MS = 1_000L
        private const val PARTIAL_MIN_NEW_AUDIO = P.SAMPLE_RATE * 3 / 10

        /** no preview of the first half second: there is hardly anything to show yet */
        private const val PARTIAL_MIN_VOICED_FRAMES = P.SAMPLE_RATE / 2 / TenVad.HOP

        private fun frames(ms: Int): Int = ((ms.toLong() * P.SAMPLE_RATE / 1000 + TenVad.HOP / 2) / TenVad.HOP).toInt()

        /** @param maxSegmentMs cut sentences earlier than the model needs to, 0 = no */
        private fun newSegmenter(model: SpeechModel, silenceMs: Int, maxSegmentMs: Int = 0): VadSegmenter {
            val samplesPerFrame = TenVad.HOP.toFloat()
            val maxSeconds = if (maxSegmentMs > 0) {
                minOf(model.maxSegmentSeconds, (maxSegmentMs / 1000f).coerceAtLeast(MIN_MAX_SEGMENT_S))
            } else model.maxSegmentSeconds
            // floor: the hard limit must never be exceeded (fixed NPU input window)
            val hardMax = (maxSeconds * P.SAMPLE_RATE / samplesPerFrame).toInt()
            val softMax = ((maxSeconds - 4f).coerceAtLeast(minOf(5f, maxSeconds)) * P.SAMPLE_RATE / samplesPerFrame)
                .toInt().coerceAtMost(hardMax)
            return VadSegmenter(
                onset = VAD_ONSET,
                offset = VAD_OFFSET,
                minSilenceFrames = frames(silenceMs).coerceAtLeast(1),
                minSpeechFrames = frames(MIN_SPEECH_MS),
                softMaxFrames = softMax,
                hardMaxFrames = hardMax,
                shortSilenceFrames = frames(SHORT_SILENCE_MS),
            )
        }

        /**
         * One worker thread for the whole process, never quit. [cachedEngine] outlives service
         * instances, and with a thread per instance a quick unbind + rebind could release the
         * engine on the old thread while the new one is decoding with it (a native
         * use-after-free). On a single thread every engine access is serialized.
         */
        private val workerLooper: Looper by lazy {
            HandlerThread("voice-worker").apply { start() }.looper
        }

        /**
         * Survives service re-creation as long as the `:voice` process is alive.
         * Only touched on the [workerLooper] thread.
         */
        private var cachedEngine: VoiceEngine? = null

        /** tiny (no model file, ~100 KB of state), kept for the life of the process */
        private var vad: TenVad? = null

        private fun releaseEngine() {
            cachedEngine?.release()
            cachedEngine = null
        }
    }
}
