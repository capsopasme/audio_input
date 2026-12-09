/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 capsopasme and Fcitx5 for Android Contributors
 */
package io.github.capsopasme.audioinput.asr

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.DeadObjectException
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.RemoteException
import android.util.Log
import java.util.concurrent.atomic.AtomicInteger
import io.github.capsopasme.audioinput.asr.VoiceProtocol as P

/**
 * Input method side of the recognizer. Binds to [VoiceRecognitionService] in the `:voice` process.
 * Main thread only; all callbacks are delivered on the main thread.
 */
class VoiceClient(private val context: Context, private val listener: Listener) {

    interface Listener {
        fun onLoading() {}
        fun onReady(backend: String, fallback: Boolean, loadMillis: Long) {}
        fun onPartial(text: String) {}
        fun onFinal(text: String) {}

        /** with the language and audio event the model detected ("" if it doesn't tell) */
        fun onFinal(text: String, lang: String, event: String) = onFinal(text)
        fun onError(message: String) {}

        /** @param reason [P.REASON_PREEMPTED] when another session took over, else "" */
        fun onError(message: String, reason: String) = onError(message)

        /** a low-priority session that gave way may start again ([P.EVT_PREEMPT_ENDED]) */
        fun onPreemptEnded() {}

        /** @param autoStopped the recognizer ended the session because nobody spoke for a while */
        fun onDone(autoStopped: Boolean) {}
        fun onTestResult(text: String, backend: String, loadMillis: Long, decodeMillis: Long, audioMillis: Long) {}

        /** the recognizer process died during a session, most likely a native crash */
        fun onServiceCrashed() {}
    }

    private var service: Messenger? = null
    private var bound = false
    private val pending = ArrayDeque<Message>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeSession = 0

    private val incoming = Messenger(Handler(Looper.getMainLooper()) { msg ->
        handleEvent(msg)
        true
    })

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder) {
            service = Messenger(binder)
            drainPending()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            clearPending()
            val crashedSession = activeSession != 0
            activeSession = 0
            // The recognizer process died (a native crash or exit() during model loading, or
            // killed by the system). While the binding exists the system would restart it right
            // away, an empty process that only costs memory and a cold start. Let it go, the
            // next start() / preload() binds again.
            unbind()
            if (crashedSession) {
                listener.onServiceCrashed()
            } else {
                // Whatever session made a low-priority one give way died with the process, and
                // its EVT_PREEMPT_ENDED with it: the waiting session may start again.
                listener.onPreemptEnded()
            }
        }

        override fun onBindingDied(name: ComponentName?) {
            onServiceDisconnected(name)
        }

        override fun onNullBinding(name: ComponentName?) {
            onServiceDisconnected(name)
        }
    }

    fun bind() {
        if (bound) return
        bound = try {
            context.bindService(
                Intent(context, VoiceRecognitionService::class.java),
                connection,
                Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT
            )
        } catch (_: SecurityException) {
            false
        }
        if (!bound) {
            // the connection is registered even when binding fails
            try {
                context.unbindService(connection)
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    fun unbind() {
        if (!bound) return
        activeSession = 0
        clearPending()
        try {
            context.unbindService(connection)
        } catch (_: IllegalArgumentException) {
        }
        bound = false
        service = null
    }

    /**
     * Last resort when the recognizer stops answering (a native call that never returns, e.g. a
     * wedged DSP): kill the `:voice` process. It belongs to this app, so that's allowed. The next
     * session starts a fresh one.
     */
    fun killService() {
        unbind()
        val am = context.getSystemService(ActivityManager::class.java) ?: return
        val name = context.packageName + ":voice"
        am.runningAppProcesses?.firstOrNull { it.processName == name }?.let {
            Log.w(TAG, "Killing unresponsive recognizer process ${it.pid}")
            Process.killProcess(it.pid)
        }
    }

    /**
     * Report a failed bind asynchronously (the caller may still be starting the microphone,
     * which the error handler is expected to stop) instead of queueing messages forever.
     */
    private fun bindOrFail(): Boolean {
        bind()
        if (!bound) mainHandler.post { listener.onError("Cannot connect to the recognizer service") }
        return bound
    }

    val isSessionActive: Boolean
        get() = activeSession != 0

    /** id of the running session, 0 if none */
    val currentSession: Int
        get() = activeSession

    /** @return the new session id, 0 if the recognizer can't be reached */
    fun start(
        model: SpeechModel,
        language: SpeechLanguage,
        itn: Boolean,
        partial: Boolean,
        silenceMs: Int,
        idleStopMs: Int,
        avoidQnn: Boolean,
        lowPriority: Boolean = false,
        maxSegmentMs: Int = 0,
    ): Int {
        if (!bindOrFail()) return 0
        activeSession = nextSessionId()
        post(P.MSG_START) {
            putString(P.KEY_MODEL, model.name)
            putString(P.KEY_LANGUAGE, language.name)
            putBoolean(P.KEY_ITN, itn)
            putBoolean(P.KEY_PARTIAL, partial)
            putInt(P.KEY_SILENCE_MS, silenceMs)
            putInt(P.KEY_IDLE_STOP_MS, idleStopMs)
            putBoolean(P.KEY_AVOID_QNN, avoidQnn)
            if (lowPriority) putBoolean(P.KEY_LOW_PRIORITY, true)
            if (maxSegmentMs > 0) putInt(P.KEY_MAX_SEGMENT_MS, maxSegmentMs)
        }
        return activeSession
    }

    /**
     * Main thread only. Every message to the service goes through the same queue in the same
     * order: sending audio straight from the capture thread could overtake MSG_START (still
     * pending while the service connects) or audio queued before it, and the service would drop
     * the first chunks of a sentence or receive them out of order.
     *
     * @param id session the audio was recorded for; audio of an older session is dropped
     */
    fun sendAudio(pcm: ShortArray, id: Int) {
        if (id == 0 || id != activeSession || !bound) return
        val m = Message.obtain(null, P.MSG_AUDIO, id, 0)
        m.data = Bundle().apply { putShortArray(P.KEY_PCM16, pcm) }
        pendingOrSend(m)
    }

    private fun pendingOrSend(m: Message) {
        // keep the order: while a backlog is being drained, new messages queue behind it
        if (service != null && pending.isEmpty()) {
            send(m)
            return
        }
        if (!bound) return // bindService() failed, nobody will ever drain the queue
        if (m.what == P.MSG_AUDIO) {
            val pcm = m.data.getShortArray(P.KEY_PCM16) ?: return
            if (pendingAudioSamples + pcm.size > MAX_PENDING_AUDIO_SAMPLES) {
                // the service doesn't come up: keep the queue bounded (~60 s of audio)
                return
            }
            pendingAudioSamples += pcm.size
            // Fewer, bigger messages: one per second of audio instead of ten. Never merged
            // across sessions or across a control message.
            val last = pending.lastOrNull()?.takeIf { it.what == P.MSG_AUDIO && it.arg1 == m.arg1 }
            val lastPcm = last?.data?.getShortArray(P.KEY_PCM16)
            if (last != null && lastPcm != null && lastPcm.size + pcm.size <= MERGED_AUDIO_SAMPLES) {
                last.data.putShortArray(P.KEY_PCM16, lastPcm + pcm)
                m.recycle()
                return
            }
        }
        // connected with a backlog: the drain already scheduled sends it in order
        pending.addLast(m)
    }

    /** total samples in the audio messages of [pending] */
    private var pendingAudioSamples = 0

    /**
     * Sends the backlog that built up while the service was connecting, a bounded amount at a
     * time: oneway binder calls share ~0.5 MB of buffer in the receiving process, and a burst
     * larger than that fails (the failure would also swallow a MSG_STOP queued behind the audio).
     */
    private fun drainPending() {
        mainHandler.removeCallbacks(drainRunnable)
        var bytes = 0
        while (service != null && pending.isNotEmpty() && bytes < DRAIN_BYTES_PER_PASS) {
            val m = pending.removeFirst()
            val pcm = if (m.what == P.MSG_AUDIO) m.data.getShortArray(P.KEY_PCM16) else null
            if (pcm != null) pendingAudioSamples -= pcm.size
            bytes += (pcm?.size ?: 0) * 2 + 512
            send(m)
        }
        if (pending.isEmpty()) pendingAudioSamples = 0
        else if (service != null) mainHandler.post(drainRunnable)
    }

    private val drainRunnable = Runnable { drainPending() }

    /** @param id only stop if this session is still the active one */
    fun stop(id: Int = activeSession) {
        if (activeSession == 0 || id != activeSession) return
        post(P.MSG_STOP)
    }

    fun cancel() {
        if (activeSession == 0) return
        post(P.MSG_CANCEL)
        activeSession = 0
    }

    /**
     * Load the model into the recognizer process ahead of time, so that the first [start]
     * doesn't wait for it. No events are delivered for a preload (it has no session); errors are
     * reported again by the next [start]. Does nothing while a session is running.
     */
    fun preload(model: SpeechModel, language: SpeechLanguage, itn: Boolean, silenceMs: Int, avoidQnn: Boolean) {
        if (activeSession != 0) return
        bind()
        if (!bound) return
        val m = Message.obtain(null, P.MSG_PRELOAD, 0, 0)
        m.data = Bundle().apply {
            putString(P.KEY_MODEL, model.name)
            putString(P.KEY_LANGUAGE, language.name)
            putBoolean(P.KEY_ITN, itn)
            putInt(P.KEY_SILENCE_MS, silenceMs)
            putBoolean(P.KEY_AVOID_QNN, avoidQnn)
        }
        pendingOrSend(m)
    }

    /** An explicit self test also retries the NPU after its initialization crashed once */
    fun selfTest(model: SpeechModel, language: SpeechLanguage, itn: Boolean) {
        if (!bindOrFail()) return
        activeSession = nextSessionId()
        post(P.MSG_SELF_TEST) {
            putString(P.KEY_MODEL, model.name)
            putString(P.KEY_LANGUAGE, language.name)
            putBoolean(P.KEY_ITN, itn)
            putBoolean(P.KEY_FORCE_QNN, true)
        }
    }

    private inline fun post(what: Int, fill: Bundle.() -> Unit = {}) {
        val m = Message.obtain(null, what, activeSession, 0)
        m.data = Bundle().apply(fill)
        pendingOrSend(m)
    }

    private fun clearPending() {
        mainHandler.removeCallbacks(drainRunnable)
        pending.clear()
        pendingAudioSamples = 0
    }

    private fun send(m: Message) {
        m.replyTo = incoming
        val what = m.what
        val id = m.arg1
        try {
            service?.send(m)
        } catch (e: DeadObjectException) {
            // the process died: onServiceDisconnected reports it
            Log.w(TAG, "recognizer gone", e)
        } catch (e: RemoteException) {
            // e.g. the receiving side's binder buffer is full
            Log.w(TAG, "cannot send message $what", e)
            if (what != P.MSG_AUDIO && what != P.MSG_PRELOAD && id != 0 && id == activeSession) {
                // a lost MSG_START / MSG_STOP would leave the session hanging until a watchdog
                activeSession = 0
                mainHandler.post { listener.onError(e.javaClass.simpleName) }
            }
        }
    }

    private fun handleEvent(msg: Message) {
        if (msg.what == P.EVT_PREEMPT_ENDED) {
            // about a session that already ended; only of interest while no other one runs
            if (activeSession == 0) listener.onPreemptEnded()
            return
        }
        if (msg.arg1 != activeSession || activeSession == 0) return
        val d = msg.data
        when (msg.what) {
            P.EVT_LOADING -> listener.onLoading()
            P.EVT_READY -> listener.onReady(
                d.getString(P.KEY_BACKEND) ?: "", d.getBoolean(P.KEY_FALLBACK), d.getLong(P.KEY_LOAD_MS)
            )
            P.EVT_PARTIAL -> listener.onPartial(d.getString(P.KEY_TEXT) ?: "")
            P.EVT_FINAL -> listener.onFinal(
                d.getString(P.KEY_TEXT) ?: "", d.getString(P.KEY_LANG) ?: "", d.getString(P.KEY_EVENT) ?: ""
            )
            P.EVT_ERROR -> {
                activeSession = 0
                listener.onError(d.getString(P.KEY_MESSAGE) ?: "", d.getString(P.KEY_REASON) ?: "")
            }
            P.EVT_DONE -> {
                activeSession = 0
                listener.onDone(d.getBoolean(P.KEY_AUTO_STOPPED, false))
            }
            P.EVT_TEST_RESULT -> {
                activeSession = 0
                listener.onTestResult(
                    d.getString(P.KEY_TEXT) ?: "",
                    d.getString(P.KEY_BACKEND) ?: "",
                    d.getLong(P.KEY_LOAD_MS),
                    d.getLong(P.KEY_DECODE_MS),
                    d.getLong(P.KEY_AUDIO_MS),
                )
            }
        }
    }

    companion object {
        private const val TAG = "VoiceClient"

        /** audio queued while the service connects, at most */
        private const val MAX_PENDING_AUDIO_SAMPLES = P.SAMPLE_RATE * 60

        /** queued audio is merged into messages of up to 1 s (32 KB) */
        private const val MERGED_AUDIO_SAMPLES = P.SAMPLE_RATE

        /** sent per main loop pass when draining the queue */
        private const val DRAIN_BYTES_PER_PASS = 128 * 1024

        /**
         * Shared by every client in this process: the keyboard and the settings self test have
         * their own [VoiceClient], and the service tells sessions apart by id only, so a late
         * MSG_STOP / audio chunk of a closed session must never match a new session.
         */
        private val sessionIds = AtomicInteger(0)

        private fun nextSessionId(): Int {
            while (true) {
                val id = sessionIds.incrementAndGet()
                if (id != 0) return id // 0 means "no session"
            }
        }
    }
}
