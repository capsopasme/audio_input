/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 capsopasme
 */
package io.github.capsopasme.audioinput.ime

import io.github.capsopasme.audioinput.ime.TranscriptText.Style
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscriptTextTest {
    private fun join(p: List<TranscriptText.Piece>) = p.joinToString("") { it.text }

    @Test
    fun englishThenChineseBeingTranslated() {
        val p = TranscriptText.pieces("Hello.", listOf("明天见" to true), "")
        assertEquals("Hello. 明天见→…", join(p))
        assertEquals(Style.WAITING, p.last().style)
    }

    @Test
    fun noTrailingSpaceAndLiveAfterTheMark() {
        assertEquals("你好→… 再见", join(TranscriptText.pieces("", listOf("你好" to true), "再见")))
        assertEquals("你好→…", join(TranscriptText.pieces("", listOf("你好" to true), "")))
    }

    @Test
    fun translatedSentenceWaitingForAnEarlierOneShowsItsEnglish() {
        val p = TranscriptText.pieces("", listOf("第一句" to true, "Second." to false, "OK" to false), "")
        assertEquals("第一句→… Second. OK", join(p))
        assertEquals(
            listOf(Style.WAITING, Style.COMMITTED, Style.WAITING, Style.COMMITTED, Style.WAITING),
            p.map { it.style },
        )
    }

    @Test
    fun chineseNextToChineseTakesNoSpace() {
        assertEquals("今天下雨明天", join(TranscriptText.pieces("今天下雨", emptyList(), "明天")))
        assertEquals("好的，明天", join(TranscriptText.pieces("好的，", emptyList(), "明天")))
    }

    @Test
    fun committedTextKeepsItsOwnSpacing() {
        assertEquals("Hi there", join(TranscriptText.pieces("Hi ", emptyList(), "there")))
        assertEquals("Hi", join(TranscriptText.pieces("Hi", emptyList(), "")))
        assertEquals("", join(TranscriptText.pieces("", emptyList(), "")))
    }

    @Test
    fun punctuationSticksToTheWordBefore() {
        assertEquals("Wait, what", join(TranscriptText.pieces("Wait", emptyList(), ", what")))
        assertFalse(TranscriptText.needsSpace('t', ','))
        assertTrue(TranscriptText.needsSpace('.', '明'))
    }
}
