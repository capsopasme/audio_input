/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 capsopasme
 */
package io.github.capsopasme.audioinput.ime

/**
 * How the panel's transcript is put together, in three looks: what was typed already (dim), the
 * sentences still on their way through 中→英 (in between, a sentence still being translated
 * marked "→…"), and the sentence being recognized (bright). Pure logic, for the tests.
 */
object TranscriptText {
    enum class Style { COMMITTED, WAITING, LIVE }

    data class Piece(val text: String, val style: Style)

    const val TRANSLATING_MARK = "→…"

    /**
     * [queued]: (text, still being translated) per sentence, oldest first. Pieces are separated
     * by a space where text next to Latin script needs one (Chinese next to Chinese takes none);
     * never a space at either end.
     */
    fun pieces(committed: String, queued: List<Pair<String, Boolean>>, live: String): List<Piece> {
        val out = ArrayList<Piece>(queued.size + 3)
        var last: Char? = null
        fun add(text: String, style: Style) {
            if (text.isEmpty()) return
            val l = last
            if (l != null && needsSpace(l, text.first())) out += Piece(" ", Style.COMMITTED)
            out += Piece(text, style)
            last = text.last()
        }
        add(committed, Style.COMMITTED)
        for ((text, translating) in queued) {
            val t = text.trim()
            if (t.isNotEmpty()) add(if (translating) t + TRANSLATING_MARK else t, Style.WAITING)
        }
        add(live.trim(), Style.LIVE)
        return out
    }

    fun needsSpace(left: Char, right: Char): Boolean {
        if (left.isWhitespace() || right.isWhitespace()) return false
        // closing punctuation sticks to what it closes
        if (right in ",.!?;:)]}%'\"") return false
        if (isWide(left) && isWide(right)) return false
        // full-width punctuation carries its own space
        if (isFullWidthPunctuation(left)) return false
        return true
    }

    /** CJK text and punctuation (not "…": after the translating mark comes a space) */
    private fun isWide(c: Char): Boolean = c.code >= 0x2E80

    private fun isFullWidthPunctuation(c: Char): Boolean = c.code in 0x3000..0x303F || c.code in 0xFF00..0xFFEF
}
