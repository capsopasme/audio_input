/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 capsopasme
 */
package io.github.capsopasme.audioinput.translate

import io.github.capsopasme.audioinput.translate.TranslationQueue.Commit.ENGLISH
import io.github.capsopasme.audioinput.translate.TranslationQueue.Commit.FAILED
import io.github.capsopasme.audioinput.translate.TranslationQueue.Commit.ORIGINAL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslationQueueTest {
    private class Recorder : TranslationQueue.Sink {
        val sent = ArrayList<Pair<Int, String>>()
        val cancelled = ArrayList<Int>()
        val committed = ArrayList<Pair<String, TranslationQueue.Commit>>()
        override fun send(id: Int, text: String) { sent += id to text }
        override fun cancel(id: Int) { cancelled += id }
        override fun commit(text: String, kind: TranslationQueue.Commit) { committed += text to kind }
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
        assertEquals(listOf("First." to ENGLISH, "Second." to ENGLISH), r.committed)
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
        assertEquals(listOf("你好" to FAILED, "再见" to FAILED), r.committed)
    }

    @Test
    fun verbatimWaitsForEarlierSentences() {
        val r = Recorder()
        val q = TranslationQueue(r)
        q.addVerbatim("OK")
        assertEquals(listOf("OK" to ENGLISH), r.committed)
        val a = q.add("明天见")
        q.addVerbatim("123")
        assertEquals(1, r.committed.size)
        q.onResult(a, "See you tomorrow.")
        assertEquals(listOf("OK" to ENGLISH, "See you tomorrow." to ENGLISH, "123" to ENGLISH), r.committed)
    }

    @Test
    fun originalWaitsForEarlierTranslations() {
        // 中→英 switched off while a sentence is still being translated
        val r = Recorder()
        val q = TranslationQueue(r)
        val a = q.add("第一句")
        q.addOriginal("第二句")
        assertTrue(r.committed.isEmpty())
        assertEquals(listOf(true, false), q.queued.map { it.translating })
        assertEquals(listOf(false, true), q.queued.map { it.original })
        q.onResult(a, "First.")
        assertEquals(listOf("First." to ENGLISH, "第二句" to ORIGINAL), r.committed)
        assertTrue(q.isEmpty)
        q.addOriginal("第三句")  // nothing ahead of it: straight in
        assertEquals("第三句" to ORIGINAL, r.committed.last())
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
        assertEquals(listOf("一" to FAILED, "Two" to ENGLISH), r.committed)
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
        assertEquals(listOf("First." to ENGLISH, "Second." to ENGLISH, "OK" to ENGLISH, "第三句" to FAILED), r.committed)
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
