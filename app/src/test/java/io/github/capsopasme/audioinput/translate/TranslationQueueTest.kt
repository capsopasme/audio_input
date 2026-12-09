/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 capsopasme
 */
package io.github.capsopasme.audioinput.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslationQueueTest {
    private class Recorder : TranslationQueue.Sink {
        val sent = ArrayList<Pair<Int, String>>()
        val cancelled = ArrayList<Int>()
        val committed = ArrayList<Pair<String, Boolean>>()
        override fun send(id: Int, text: String) { sent += id to text }
        override fun cancel(id: Int) { cancelled += id }
        override fun commit(text: String, translated: Boolean) { committed += text to translated }
    }

    @Test
    fun commitsInSpokenOrder() {
        val r = Recorder()
        val q = TranslationQueue(r)
        val a = q.add("第一句")
        val b = q.add("第二句")
        q.onResult(b, "Second.")
        assertTrue(r.committed.isEmpty())
        assertEquals(2, q.pending)
        q.onResult(a, "First.")
        assertEquals(listOf("First." to true, "Second." to true), r.committed)
        assertTrue(q.isEmpty)
    }

    @Test
    fun failedSentenceKeepsTheOriginal() {
        val r = Recorder()
        val q = TranslationQueue(r)
        val a = q.add("你好")
        val b = q.add("再见")
        q.onFailed(a)
        q.onResult(b, "")  // empty answer counts as failed
        assertEquals(listOf("你好" to false, "再见" to false), r.committed)
    }

    @Test
    fun verbatimWaitsForEarlierSentences() {
        val r = Recorder()
        val q = TranslationQueue(r)
        q.addVerbatim("OK")
        assertEquals(listOf("OK" to true), r.committed)
        val a = q.add("明天见")
        q.addVerbatim("123")
        assertEquals(1, r.committed.size)
        q.onResult(a, "See you tomorrow.")
        assertEquals(listOf("OK" to true, "See you tomorrow." to true, "123" to true), r.committed)
    }

    @Test
    fun clearDropsEverythingAndCancels() {
        val r = Recorder()
        val q = TranslationQueue(r)
        val a = q.add("一")
        val b = q.add("二")
        q.clear()
        assertEquals(listOf(a, b), r.cancelled)
        q.onResult(a, "One")
        assertTrue(r.committed.isEmpty())
    }

    @Test
    fun failAllCommitsOriginalsInOrder() {
        val r = Recorder()
        val q = TranslationQueue(r)
        val a = q.add("一")
        val b = q.add("二")
        q.onResult(b, "Two")
        q.failAll()
        assertEquals(listOf("一" to false, "Two" to true), r.committed)
        assertEquals(listOf(a), r.cancelled)
        assertTrue(q.isEmpty)
    }

    @Test
    fun previewShowsOnlyUntranslatedSentencesAsTranslating() {
        val r = Recorder()
        val q = TranslationQueue(r)
        val a = q.add("第一句")
        val b = q.add("第二句")
        q.addVerbatim("OK")
        q.onResult(b, "Second.")
        val c = q.add("第三句")
        q.onFailed(c)
        val shown = q.queued
        assertEquals(listOf("第一句", "Second.", "OK", "第三句"), shown.map { it.text })
        assertEquals(listOf(true, false, false, false), shown.map { it.translating })
        assertEquals(listOf(false, false, false, true), shown.map { it.failed })
        q.onResult(a, "First.")
        assertTrue(q.queued.isEmpty())
        assertEquals(listOf("First." to true, "Second." to true, "OK" to true, "第三句" to false), r.committed)
    }

    @Test
    fun lateResultForUnknownIdIsIgnored() {
        val r = Recorder()
        val q = TranslationQueue(r)
        q.onResult(99, "x")
        assertTrue(r.committed.isEmpty())
    }

    @Test
    fun englishPunctuation() {
        assertEquals("Hello, world. How are you?", TranslationQueue.englishText("Hello，world。How are you？"))
        assertEquals("He said \"yes\" (twice).", TranslationQueue.englishText("He said “yes”（twice）。"))
        assertEquals("a, b", TranslationQueue.englishText("a 、 b"))
        assertEquals("Fine.", TranslationQueue.englishText("  Fine.  "))
    }
}
