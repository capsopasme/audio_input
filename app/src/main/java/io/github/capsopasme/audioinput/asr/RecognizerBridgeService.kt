/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 capsopasme
 */
package io.github.capsopasme.audioinput.asr

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.RemoteException
import android.util.Log
import java.security.MessageDigest
import io.github.capsopasme.audioinput.ime.NpuHealth
import io.github.capsopasme.audioinput.settings.Prefs
import io.github.capsopasme.audioinput.asr.VoiceProtocol as P

/**
 * Lets the companion assistant app (capsopasme/Assistant) use this app's recognizer without the
 * keyboard: the assistant records the microphone itself and streams 16 kHz PCM here; this service
 * forwards it to the `:voice` recognizer with the model and options chosen in this app's settings
 * (including the NPU crash fallback), and relays the results.
 *
 * Same messages as [VoiceProtocol]; MSG_START needs no model keys (they come from the settings),
 * KEY_PARTIAL / KEY_SILENCE_MS / KEY_IDLE_STOP_MS / KEY_LANGUAGE (a SenseVoice code: the captions
 * detect the language whatever the keyboard is set to) are optional overrides, KEY_LOW_PRIORITY and
 * KEY_MAX_SEGMENT_MS are passed on (the assistant's live captions: they give way to the keyboard
 * and get EVT_PREEMPT_ENDED when it is done). EVT_FINAL carries KEY_LANG / KEY_EVENT.
 *
 * While a client stays bound, this process and the `:voice` process stay bound too, so the loaded
 * model stays in memory: no reload (seconds of CPU / NPU work) for each dictation. Only allowed
 * callers are served: one of the [ALLOWED] packages, signed with this app's key, or else with the
 * key it had the first time it used this service (pinned, see [allowed]).
 */
class RecognizerBridgeService : Service() {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private lateinit var client: VoiceClient

    /** the external session currently forwarded: its reply target and its own id */
    private var replyTo: Messenger? = null
    private var externalId = 0
    private var internalId = 0
    private var sessionModel: SpeechModel? = null
    private var allowedUid = -1

    /** the session is still waiting for EVT_READY (the model may be loading) */
    private var loading = false

    /** MSG_STOP was forwarded, the last sentence is being decoded */
    private var stopping = false

    /** the low-priority session that gave way to the keyboard: told when it may start again */
    private var preemptedTo: Messenger? = null
    private var preemptedId = 0

    private val incoming = Messenger(Handler(Looper.getMainLooper()) { msg ->
        handle(msg)
        true
    })

    private val listener = object : VoiceClient.Listener {
        override fun onLoading() = forward(P.EVT_LOADING)

        override fun onReady(backend: String, fallback: Boolean, loadMillis: Long) {
            loading = false
            // already stopped: the finish watchdog (armed with the load time included) stays
            if (!stopping) main.removeCallbacks(watchdog)
            forward(P.EVT_READY) {
                putString(P.KEY_BACKEND, backend)
                putBoolean(P.KEY_FALLBACK, fallback)
                putLong(P.KEY_LOAD_MS, loadMillis)
            }
        }

        override fun onPartial(text: String) = forward(P.EVT_PARTIAL) { putString(P.KEY_TEXT, text) }

        override fun onFinal(text: String, lang: String, event: String) {
            NpuHealth.crashesInARow = 0
            forward(P.EVT_FINAL) {
                putString(P.KEY_TEXT, text)
                putString(P.KEY_LANG, lang)
                putString(P.KEY_EVENT, event)
            }
        }

        override fun onError(message: String, reason: String) {
            if (reason == P.REASON_PREEMPTED && externalId != 0) {
                preemptedTo = replyTo
                preemptedId = externalId
            }
            forward(P.EVT_ERROR) {
                putString(P.KEY_MESSAGE, message)
                if (reason.isNotEmpty()) putString(P.KEY_REASON, reason)
            }
            endSession()
        }

        override fun onPreemptEnded() {
            val to = preemptedTo ?: return
            val id = preemptedId
            preemptedTo = null
            preemptedId = 0
            // only if the assistant hasn't started anything else meanwhile
            if (externalId == 0) reply(to, P.EVT_PREEMPT_ENDED, id)
        }

        override fun onDone(autoStopped: Boolean) {
            forward(P.EVT_DONE) { if (autoStopped) putBoolean(P.KEY_AUTO_STOPPED, true) }
            endSession()
        }

        override fun onServiceCrashed() {
            // same policy as the keyboard: the second crash in a row switches to the CPU model
            NpuHealth.crashesInARow++
            val model = sessionModel
            val avoid = NpuHealth.crashesInARow >= 2 && model?.isQnn == true && !NpuHealth.avoidQnn
            if (avoid) NpuHealth.avoidQnn = true
            forward(P.EVT_ERROR) {
                putString(P.KEY_MESSAGE, if (avoid) "识别进程崩溃，已改用 CPU 模型" else "识别进程崩溃，请重试")
            }
            endSession()
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs.get(this)
        client = VoiceClient(this, listener)
    }

    override fun onBind(intent: Intent?): IBinder = incoming.binder

    override fun onUnbind(intent: Intent?): Boolean {
        if (internalId != 0) client.cancel()
        endSession()
        preemptedTo = null
        client.unbind()
        // checked again for the next client: the uid may belong to another app by then
        allowedUid = -1
        return false
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        client.unbind()
        super.onDestroy()
    }

    /**
     * The caller must be one of the [ALLOWED] packages. A package name alone proves nothing
     * (anyone can install an app under that name), so it must also be signed with this app's own
     * key, or, if the assistant is signed with another key, with the same key as the first time
     * it was served (trust on first use; reinstalling this app forgets it).
     */
    private fun allowed(uid: Int): Boolean {
        if (uid == allowedUid) return true
        val pkg = packageManager.getPackagesForUid(uid)?.firstOrNull { it in ALLOWED } ?: return false
        val ok = packageManager.checkSignatures(Process.myUid(), uid) == PackageManager.SIGNATURE_MATCH ||
                pinnedSignerMatches(pkg)
        if (ok) allowedUid = uid
        return ok
    }

    private fun pinnedSignerMatches(pkg: String): Boolean {
        val signer = signerDigest(pkg) ?: return false
        val pins = getSharedPreferences(PINS_FILE, Context.MODE_PRIVATE)
        val pinned = pins.getString(pkg, null)
        if (pinned == null) {
            Log.i(TAG, "pinning the signing key of $pkg")
            pins.edit().putString(pkg, signer).apply()
            return true
        }
        if (pinned != signer) Log.w(TAG, "$pkg is signed with another key than before, refused")
        return pinned == signer
    }

    /** SHA-256 of the package's original signing certificate (key rotation keeps it) */
    private fun signerDigest(pkg: String): String? {
        val info = try {
            packageManager.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo
        } catch (_: PackageManager.NameNotFoundException) {
            null
        } ?: return null
        val certs = if (info.hasMultipleSigners()) {
            info.apkContentsSigners?.map { it.toByteArray() }.orEmpty()
        } else {
            listOfNotNull(info.signingCertificateHistory?.firstOrNull()?.toByteArray())
        }
        return if (certs.isEmpty()) null else certs.map { sha256(it) }.sorted().joinToString(",")
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun handle(msg: Message) {
        if (!allowed(msg.sendingUid)) {
            Log.w(TAG, "refused a request from uid ${msg.sendingUid}")
            reply(msg.replyTo, P.EVT_ERROR, msg.arg1) { putString(P.KEY_MESSAGE, "not allowed") }
            return
        }
        val d = msg.data
        when (msg.what) {
            P.MSG_PRELOAD -> client.preload(prefs.model, prefs.language, prefs.itn, prefs.silenceMs, NpuHealth.avoidQnn)
            P.MSG_START -> start(msg, d)
            P.MSG_AUDIO -> {
                if (msg.arg1 != externalId || internalId == 0) return
                val pcm = d.getShortArray(P.KEY_PCM16) ?: return
                client.sendAudio(pcm, internalId)
            }
            P.MSG_STOP -> if (msg.arg1 == externalId && internalId != 0 && !stopping) {
                client.stop(internalId)
                stopping = true
                // Stopped before the model finished loading: the load still has to finish before
                // the last sentence can be decoded. A shorter deadline would kill a slow but
                // healthy first load, and an interrupted NPU load counts as a crash.
                val model = sessionModel ?: prefs.model
                armWatchdog(model.finishTimeoutSeconds + if (loading) model.loadTimeoutSeconds else 0)
            }
            P.MSG_CANCEL -> if (msg.arg1 == externalId && internalId != 0) {
                client.cancel()
                endSession()
            }
        }
    }

    private fun start(msg: Message, d: Bundle) {
        // a new session replaces an unfinished one
        if (internalId != 0) {
            forward(P.EVT_ERROR) { putString(P.KEY_MESSAGE, "interrupted") }
            client.cancel()
            endSession()
        }
        val model = prefs.model
        preemptedTo = null
        replyTo = msg.replyTo
        externalId = msg.arg1
        sessionModel = model
        internalId = client.start(
            model = model,
            language = d.getString(P.KEY_LANGUAGE)?.let { v ->
                SpeechLanguage.fromCode(v) ?: SpeechLanguage.entries.firstOrNull { it.name == v }
            } ?: prefs.language,
            itn = prefs.itn,
            partial = if (d.containsKey(P.KEY_PARTIAL)) d.getBoolean(P.KEY_PARTIAL) else prefs.partial,
            silenceMs = d.getInt(P.KEY_SILENCE_MS, prefs.silenceMs).coerceIn(200, 2000),
            idleStopMs = d.getInt(P.KEY_IDLE_STOP_MS, prefs.idleStopSeconds * 1000).coerceAtLeast(0),
            avoidQnn = NpuHealth.avoidQnn,
            lowPriority = d.getBoolean(P.KEY_LOW_PRIORITY, false),
            maxSegmentMs = d.getInt(P.KEY_MAX_SEGMENT_MS, 0).coerceAtLeast(0),
        )
        if (internalId == 0) {
            forward(P.EVT_ERROR) { putString(P.KEY_MESSAGE, "识别服务无法启动") }
            endSession()
            return
        }
        loading = true
        stopping = false
        armWatchdog(model.loadTimeoutSeconds)
    }

    /** No answer while loading or finishing: a wedged DSP. Kill the recognizer, report it. */
    private val watchdog = Runnable {
        if (internalId == 0) return@Runnable
        Log.w(TAG, "recognizer unresponsive, killing it")
        client.killService()
        forward(P.EVT_ERROR) { putString(P.KEY_MESSAGE, "识别服务无响应，已重置") }
        endSession()
    }

    private fun armWatchdog(seconds: Int) {
        main.removeCallbacks(watchdog)
        main.postDelayed(watchdog, seconds * 1000L)
    }

    private fun endSession() {
        main.removeCallbacks(watchdog)
        loading = false
        stopping = false
        internalId = 0
        externalId = 0
        replyTo = null
        sessionModel = null
    }

    private fun forward(what: Int, fill: Bundle.() -> Unit = {}) {
        if (externalId == 0) return
        reply(replyTo, what, externalId, fill)
    }

    private fun reply(to: Messenger?, what: Int, id: Int, fill: Bundle.() -> Unit = {}) {
        to ?: return
        val m = Message.obtain(null, what, id, 0)
        m.data = Bundle().apply(fill)
        try {
            to.send(m)
        } catch (_: RemoteException) {
            // the assistant went away: stop recognizing for it
            if (internalId != 0) client.cancel()
            endSession()
        }
    }

    companion object {
        private const val TAG = "RecognizerBridge"
        private const val PINS_FILE = "bridge_signers"

        /** packages allowed to use the recognizer through this service */
        private val ALLOWED = setOf("io.github.capsopasme.assistant", "io.github.capsopasme.assistant.debug")
    }
}
