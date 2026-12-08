/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 capsopasme
 */
package io.github.capsopasme.audioinput.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VadSegmenterTest {

    private fun segmenter() = VadSegmenter(
        onset = 0.5f,
        offset = 0.4f,
        minSilenceFrames = 10,
        minSpeechFrames = 8,
        softMaxFrames = 40,
        hardMaxFrames = 50,
        shortSilenceFrames = 3,
    )

    private data class Out(val atFrame: Int, val start: Int, val end: Int, val forced: Boolean, val discarded: Boolean)

    private fun run(probs: List<Float>, flush: Boolean = true): List<Out> {
        val s = segmenter()
        val out = mutableListOf<Out>()
        probs.forEachIndexed { i, p ->
            s.accept(p)?.let { out += Out(i, it.startFrame, it.endFrame, it.forced, it.discarded) }
        }
        if (flush) s.flush()?.let { out += Out(-1, it.startFrame, it.endFrame, it.forced, it.discarded) }
        return out
    }

    private fun frames(p: Float, n: Int) = List(n) { p }

    @Test
    fun sentenceEndsAtFirstQuietFrameAfterMinSilence() {
        val out = run(frames(0.1f, 10) + frames(0.9f, 20) + frames(0.1f, 40))
        assertEquals(listOf(Out(39, 10, 30, forced = false, discarded = false)), out)
    }

    @Test
    fun framesBetweenThresholdsDoNotInterruptSilence() {
        val out = run(frames(0.1f, 5) + frames(0.9f, 20) + frames(0.1f, 5) + frames(0.45f, 6) + frames(0.1f, 20))
        assertEquals(listOf(Out(34, 5, 25, forced = false, discarded = false)), out)
    }

    @Test
    fun shortBlipIsDiscarded() {
        val out = run(frames(0.9f, 4) + frames(0.1f, 20))
        assertEquals(listOf(Out(13, 0, 4, forced = false, discarded = true)), out)
    }

    @Test
    fun longSpeechIsCutAtHardLimitWithoutOverlap() {
        val out = run(frames(0.9f, 120))
        assertEquals(
            listOf(
                Out(49, 0, 50, forced = true, discarded = false),
                Out(99, 50, 100, forced = true, discarded = false),
                Out(-1, 100, 120, forced = false, discarded = false),
            ),
            out,
        )
    }

    @Test
    fun pastSoftLimitAShortPauseEndsTheSentence() {
        val out = run(frames(0.9f, 45) + frames(0.1f, 3) + frames(0.9f, 10) + frames(0.1f, 12))
        assertEquals(
            listOf(
                Out(47, 0, 45, forced = false, discarded = false),
                Out(67, 48, 58, forced = false, discarded = false),
            ),
            out,
        )
    }

    @Test
    fun flushKeepsAOneSyllableAnswer() {
        // 5 voiced frames: below minSpeechFrames (8), at least half of it
        assertEquals(listOf(Out(-1, 3, 8, forced = false, discarded = false)), run(frames(0.1f, 3) + frames(0.9f, 5)))
        // the same blip ended by silence is noise
        assertEquals(
            listOf(Out(17, 3, 8, forced = false, discarded = true)),
            run(frames(0.1f, 3) + frames(0.9f, 5) + frames(0.1f, 12)),
        )
    }

    @Test
    fun shortTailOfACutSentenceIsKept() {
        val out = run(frames(0.9f, 51) + frames(0.1f, 12))
        assertEquals(
            listOf(
                Out(49, 0, 50, forced = true, discarded = false),
                Out(60, 50, 51, forced = false, discarded = false),
            ),
            out,
        )
    }

    @Test
    fun cutInsideTrailingSilenceEndsAtTheSilenceAndLeavesNothingToDecode() {
        val out = run(frames(0.9f, 48) + frames(0.1f, 22))
        assertEquals(
            listOf(
                Out(49, 0, 48, forced = true, discarded = false),
                Out(59, 50, 50, forced = false, discarded = true),
            ),
            out,
        )
    }

    @Test
    fun stateQueries() {
        val s = segmenter()
        assertFalse(s.inSpeech)
        assertEquals(0, s.voicedSoFar)
        repeat(3) { s.accept(0.1f) }
        repeat(5) { s.accept(0.9f) }
        assertTrue(s.inSpeech)
        assertTrue(s.voicedNow)
        assertEquals(3, s.startFrame)
        assertEquals(5, s.voicedSoFar)
        s.accept(0.1f)
        assertTrue(s.inSpeech)
        assertFalse(s.voicedNow)
        s.accept(0.45f)
        assertFalse("between the thresholds: still in the trailing silence", s.voicedNow)
        s.accept(0.9f)
        assertTrue(s.voicedNow)
        assertEquals(11, s.frames)
    }

    @Test
    fun resetForgetsEverything() {
        val s = segmenter()
        repeat(20) { s.accept(0.9f) }
        s.reset()
        assertFalse(s.inSpeech)
        assertEquals(0, s.frames)
        assertNull(s.flush())
        repeat(2) { s.accept(0.1f) }
        repeat(10) { s.accept(0.9f) }
        val seg = s.flush()!!
        assertEquals(2, seg.startFrame)
        assertEquals(12, seg.endFrame)
    }
}
