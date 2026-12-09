/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 capsopasme
 */
package io.github.capsopasme.audioinput.translate

/**
 * Dictated sentences on their way through translation, committed strictly in the order they were
 * spoken: a sentence that is translated sooner than the one before it waits for it. A sentence
 * whose translation failed is committed as it was recognized (nothing dictated is ever lost).
 * Pure logic, main thread only.
 */
class TranslationQueue(private val sink: Sink) {

    interface Sink {
        /** ask for the translation of [text]; the answer comes back with [id] */
        fun send(id: Int, text: String)

        /** the request [id] is no longer needed */
        fun cancel(id: Int)

        /** put [text] into the editor as [kind] says */
        fun commit(text: String, kind: Commit)
    }

    enum class Commit {
        /** a translation, or a text that needed none: English punctuation is fixed up */
        ENGLISH,
        /** as recognized (中→英 was switched off meanwhile): untouched */
        ORIGINAL,
        /** as recognized because its translation failed */
        FAILED,
    }

    private class Item(val id: Int, val source: String) {
        var result: String? = null
        var failed = false
        var original = false  // committed as recognized, never translated
    }

    private val items = ArrayDeque<Item>()
    private var nextId = 1

    /** sentences sent and not committed yet */
    val pending: Int get() = items.size

    val isEmpty: Boolean get() = items.isEmpty()

    /**
     * A sentence not committed yet: [translating] while its translation is awaited ([text] is the
     * source then), otherwise [text] is what will be committed once the sentences before it are
     * (its translation, a text that needed none, or the source of a failed one: [failed], or of
     * one that is not translated: [original]).
     */
    class Queued(val text: String, val translating: Boolean, val failed: Boolean = false, val original: Boolean = false)

    /** the sentences not committed yet, oldest first, for the preview */
    val queued: List<Queued>
        get() = items.map { i ->
            val r = i.result
            when {
                r != null -> Queued(r, translating = false, original = i.original)
                i.failed -> Queued(i.source, translating = false, failed = true)
                else -> Queued(i.source, translating = true)
            }
        }

    /** a sentence that needs no translation still has to wait for the ones before it */
    fun addVerbatim(text: String) = addReady(text, original = false)

    /**
     * A sentence typed as recognized (中→英 was switched off) while earlier ones are still being
     * translated: it waits for them, so the text lands in the order it was spoken.
     */
    fun addOriginal(text: String) = addReady(text, original = true)

    private fun addReady(text: String, original: Boolean) {
        if (items.isEmpty()) {
            sink.commit(text, if (original) Commit.ORIGINAL else Commit.ENGLISH)
            return
        }
        val it = Item(nextId++, text)
        it.result = text
        it.original = original
        items.addLast(it)
    }

    fun add(source: String): Int {
        val it = Item(nextId++, source)
        items.addLast(it)
        sink.send(it.id, source)
        return it.id
    }

    fun onResult(id: Int, text: String) {
        val it = items.firstOrNull { i -> i.id == id } ?: return
        val t = text.trim()
        if (t.isEmpty()) it.failed = true else it.result = t
        drain()
    }

    fun onFailed(id: Int) {
        val it = items.firstOrNull { i -> i.id == id } ?: return
        it.failed = true
        drain()
    }

    /** every waiting sentence fails at once (the assistant went away, or the switch can't wait) */
    fun failAll() {
        for (it in items) if (it.result == null) {
            it.failed = true
            sink.cancel(it.id)
        }
        drain()
    }

    /** drops everything (the editor changed: nothing may land in the new one) */
    fun clear() {
        for (it in items) if (it.result == null && !it.failed) sink.cancel(it.id)
        items.clear()
    }

    private fun drain() {
        while (true) {
            val head = items.firstOrNull() ?: return
            val r = head.result
            when {
                r != null -> sink.commit(r, if (head.original) Commit.ORIGINAL else Commit.ENGLISH)
                head.failed -> sink.commit(head.source, Commit.FAILED)
                else -> return
            }
            items.removeFirst()
        }
    }

    companion object {
        private val FULLWIDTH = mapOf(
            '，' to ", ", '。' to ". ", '！' to "! ", '？' to "? ", '：' to ": ", '；' to "; ",
            '、' to ", ", '“' to "\"", '”' to "\"", '‘' to "'", '’' to "'", '（' to " (", '）' to ") ",
        )

        /**
         * English as it should land in the editor: Chinese punctuation the model may have kept
         * becomes ASCII with the usual spacing, no double spaces.
         */
        fun englishText(s: String): String {
            val sb = StringBuilder(s.length + 8)
            for (c in s) sb.append(FULLWIDTH[c] ?: c.toString())
            return sb.toString()
                .replace(Regex("[ \\t]{2,}"), " ")
                .replace(Regex(" +([,.!?:;)])"), "$1")
                .replace(Regex("\\( +"), "(")
                .trim()
        }
    }
}
