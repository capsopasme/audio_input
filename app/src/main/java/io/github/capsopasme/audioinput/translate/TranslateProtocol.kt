/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 capsopasme
 */
package io.github.capsopasme.audioinput.translate

/**
 * Messenger protocol of the assistant's TranslateBridgeService (capsopasme/Assistant,
 * translate/TranslateProtocol.kt holds the same constants: change both together).
 *
 * `Message.arg1` carries the request id; replies go to `Message.replyTo`.
 */
object TranslateProtocol {
    const val VERSION = 1

    // client -> service
    const val MSG_TRANSLATE = 1
    const val MSG_CANCEL = 2
    const val MSG_PRELOAD = 3
    const val MSG_STATUS = 4

    // service -> client
    const val EVT_RESULT = 101
    const val EVT_STATUS = 102

    const val KEY_VERSION = "version"
    const val KEY_TEXT = "text"
    const val KEY_TARGET = "target"
    const val KEY_SOURCE = "source"
    const val KEY_STATUS = "status"
    const val KEY_MESSAGE = "message"
    const val KEY_AVAILABLE = "available"
    const val KEY_GEN_MS = "gen_ms"

    const val STATUS_OK = "ok"
    const val STATUS_NO_MODEL = "no_model"
    const val STATUS_DISABLED = "disabled"
    const val STATUS_REFUSED = "refused"
}
