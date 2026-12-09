/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 capsopasme
 */
package io.github.capsopasme.audioinput.translate

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.util.Log
import io.github.capsopasme.audioinput.R
import io.github.capsopasme.audioinput.translate.TranslateProtocol as P

/**
 * Client of the assistant's offline translator (capsopasme/Assistant, Hy-MT3 on the phone's CPU):
 * a Messenger connection to its TranslateBridgeService. Main thread only.
 *
 * Every request gets exactly one answer through [Listener], always later (never from inside the
 * call that made the request): the translation, or a failure (the assistant isn't installed, has
 * no model, refused, crashed, or took longer than [TIMEOUT_MS]).
 *
 * Bound with BIND_IMPORTANT, like the assistant binds its own translator process: while the
 * keyboard is on screen and waits for a sentence, the translator runs at the keyboard's priority
 * (foreground CPUs) instead of whatever HyperOS gives a background app.
 */
class TranslateClient(private val ctx: Context, private val listener: Listener) {

    interface Listener {
        fun onTranslated(id: Int, text: String)

        /** [message] says why, for the status line; may be empty */
        fun onTranslateFailed(id: Int, status: String, message: String)
    }

    private val main = Handler(Looper.getMainLooper())
    private var service: Messenger? = null
    private var bound = false
    private var connection: ServiceConnection? = null

    /** requests sent (or waiting for the connection), by id */
    private val pending = LinkedHashMap<Int, String>()
    private val waiting = ArrayList<Message>()
    private var statusCallback: ((Boolean, String) -> Unit)? = null

    private val incoming = Messenger(Handler(Looper.getMainLooper()) { msg ->
        handle(msg)
        true
    })

    /** the assistant build that has the translator, if installed */
    fun assistantPackage(): String? = PACKAGES.firstOrNull { pkg ->
        try {
            ctx.packageManager.getServiceInfo(ComponentName(pkg, SERVICE), 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }

    val installed: Boolean get() = assistantPackage() != null

    private fun ensureBound(): Boolean {
        if (bound) return true
        val pkg = assistantPackage() ?: return false
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (connection !== this) return  // given up meanwhile
                service = Messenger(binder)
                val queued = ArrayList(waiting)
                waiting.clear()
                queued.forEach { send(it) }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                if (connection !== this) return
                // the assistant's process died: everything in flight is lost (the binding stays,
                // the system starts the service again and reconnects)
                service = null
                failAllPending("crashed", ctx.getString(R.string.translate_disconnected))
            }

            override fun onBindingDied(name: ComponentName?) {
                if (connection === this) connectionLost()
            }
        }
        bound = try {
            ctx.bindService(
                Intent().setComponent(ComponentName(pkg, SERVICE)), conn,
                Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT,
            )
        } catch (e: SecurityException) {
            Log.w(TAG, "cannot bind the translator", e)
            false
        }
        if (bound) connection = conn else runCatching { ctx.unbindService(conn) }
        return bound
    }

    private fun message(what: Int, id: Int, fill: Bundle.() -> Unit = {}): Message =
        Message.obtain(null, what, id, 0).apply {
            replyTo = incoming
            data = Bundle().apply {
                putInt(P.KEY_VERSION, P.VERSION)
                fill()
            }
        }

    private fun send(m: Message) {
        val s = service
        if (s == null) {
            waiting += m
            return
        }
        try {
            s.send(m)
        } catch (_: RemoteException) {
            // not only a dead process (that one reconnects by itself): start over with a new
            // binding, a connection that stays null would wait for nothing forever
            connectionLost()
        }
    }

    private fun connectionLost() {
        // answers first: unbind() forgets a pending status question
        failAllPending("crashed", ctx.getString(R.string.translate_disconnected))
        unbind()
    }

    private val statusTimeout = Runnable {
        val cb = statusCallback ?: return@Runnable
        statusCallback = null
        // the question is no longer asked: don't send it once the connection comes
        waiting.removeAll { it.what == P.MSG_STATUS }
        // installed (else no binding), just not answering: HyperOS may not let it start
        val reason = ctx.getString(R.string.translate_no_answer)
        if (service == null) {
            // never connected: a binding the system did not start stays dead, so drop it and
            // bind anew next time (after the user allowed the start, the next tap works)
            failAllPending("crashed", reason)
            unbind()
        }
        cb(false, reason)
    }

    /** is translation usable? [callback] gets (available, reason), within [STATUS_TIMEOUT_MS] */
    fun queryStatus(callback: (Boolean, String) -> Unit) {
        if (!ensureBound()) {
            callback(false, "")
            return
        }
        statusCallback = callback
        main.removeCallbacks(statusTimeout)
        main.postDelayed(statusTimeout, STATUS_TIMEOUT_MS)
        send(message(P.MSG_STATUS, 0))
    }

    /** start the translator process and map the model while the user is still speaking */
    fun preload() {
        if (ensureBound()) send(message(P.MSG_PRELOAD, 0))
    }

    fun translate(id: Int, text: String, target: String, source: String) {
        if (!ensureBound()) {
            // reported asynchronously like every other answer
            main.post { listener.onTranslateFailed(id, "not_installed", "") }
            return
        }
        pending[id] = text
        // before sending: a send that fails at once clears it again
        main.postDelayed(timeoutOf(id), TIMEOUT_MS)
        send(message(P.MSG_TRANSLATE, id) {
            putString(P.KEY_TEXT, text)
            putString(P.KEY_TARGET, target)
            putString(P.KEY_SOURCE, source)
        })
    }

    private val timeouts = HashMap<Int, Runnable>()

    private fun timeoutOf(id: Int): Runnable = Runnable {
        timeouts.remove(id)
        if (pending.remove(id) != null) {
            send(message(P.MSG_CANCEL, id))
            listener.onTranslateFailed(id, "timeout", "")
        }
    }.also { timeouts[id] = it }

    fun cancel(id: Int) {
        timeouts.remove(id)?.let { main.removeCallbacks(it) }
        if (pending.remove(id) == null) return
        // not sent yet (still connecting): just don't send it, rather than sending it and its cancel
        if (waiting.removeAll { it.what == P.MSG_TRANSLATE && it.arg1 == id }) return
        send(message(P.MSG_CANCEL, id))
    }

    val busy: Boolean get() = pending.isNotEmpty()

    private fun handle(msg: Message) {
        val d = msg.data
        when (msg.what) {
            P.EVT_STATUS -> {
                main.removeCallbacks(statusTimeout)
                val cb = statusCallback
                statusCallback = null
                cb?.invoke(d.getBoolean(P.KEY_AVAILABLE), d.getString(P.KEY_MESSAGE).orEmpty())
            }
            P.EVT_RESULT -> {
                val id = msg.arg1
                timeouts.remove(id)?.let { main.removeCallbacks(it) }
                if (pending.remove(id) == null) return  // cancelled or timed out meanwhile
                val status = d.getString(P.KEY_STATUS).orEmpty()
                val text = d.getString(P.KEY_TEXT).orEmpty()
                if (status == P.STATUS_OK) listener.onTranslated(id, text)
                else listener.onTranslateFailed(id, status, d.getString(P.KEY_MESSAGE).orEmpty())
            }
        }
    }

    /** answers everything in flight with a failure, after the current call has returned */
    private fun failAllPending(status: String, message: String) {
        val ids = pending.keys.toList()
        pending.clear()
        timeouts.values.forEach { main.removeCallbacks(it) }
        timeouts.clear()
        waiting.clear()
        main.removeCallbacks(statusTimeout)
        val cb = statusCallback
        statusCallback = null
        if (cb == null && ids.isEmpty()) return
        main.post {
            cb?.invoke(false, message)
            ids.forEach { listener.onTranslateFailed(it, status, message) }
        }
    }

    fun unbind() {
        main.removeCallbacks(statusTimeout)
        statusCallback = null
        connection?.let { runCatching { ctx.unbindService(it) } }
        connection = null
        service = null
        bound = false
        waiting.clear()
    }

    /** drops all requests without answers (the keyboard is going away) */
    fun close() {
        pending.keys.toList().forEach { cancel(it) }
        unbind()
        main.removeCallbacksAndMessages(null)
    }

    companion object {
        private const val TAG = "TranslateClient"
        private val PACKAGES = listOf("io.github.capsopasme.assistant", "io.github.capsopasme.assistant.debug")
        private const val SERVICE = "io.github.capsopasme.assistant.translate.TranslateBridgeService"

        /**
         * The first request starts the translator and maps a 1-2 GB model (the assistant allows
         * 40 s for that, then 15 s for the sentence); a sentence itself takes about a second.
         */
        const val TIMEOUT_MS = 60_000L
        private const val STATUS_TIMEOUT_MS = 4_000L
    }
}
