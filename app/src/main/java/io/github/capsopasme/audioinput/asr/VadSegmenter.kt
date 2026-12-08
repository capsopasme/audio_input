/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 capsopasme
 */
package io.github.capsopasme.audioinput.asr

/**
 * Turns per-frame speech probabilities (one per [TenVad.HOP] samples) into sentences.
 *
 * Hysteresis as in Silero's VADIterator: speech starts at the first frame scoring at least
 * [onset]. Its trailing silence starts at the first frame below [offset], and only a frame scoring
 * at least [onset] again cancels it; frames in between change nothing, so a breath or background
 * noise hovering around the threshold can't restart the silence count over and over. Once the
 * silence has lasted [minSilenceFrames], the sentence ends at the first quiet frame, not at the
 * moment the silence is confirmed.
 *
 * A sentence of fewer than [minSpeechFrames] frames scoring at least [onset] (a click, a cough,
 * a door) is reported as discarded instead of being decoded, unless it is the rest of a sentence
 * that was cut at [hardMaxFrames].
 *
 * Long speech: past [softMaxFrames] a short pause ([shortSilenceFrames]) is enough to end the
 * sentence, and at [hardMaxFrames] it is cut no matter what. The NPU models have a fixed input
 * window and silently drop audio past it, so the hard limit must be respected exactly.
 *
 * Frame indices count from the last [reset]. Only used on the recognizer's worker thread.
 */
internal class VadSegmenter(
    private val onset: Float,
    private val offset: Float,
    private val minSilenceFrames: Int,
    private val minSpeechFrames: Int,
    private val softMaxFrames: Int,
    private val hardMaxFrames: Int,
    private val shortSilenceFrames: Int,
) {
    init {
        require(offset <= onset)
        require(minSilenceFrames >= 1 && shortSilenceFrames >= 1)
        require(softMaxFrames in 1..hardMaxFrames)
    }

    /** a finished sentence, frames [startFrame, endFrame) */
    class Segment(val startFrame: Int, val endFrame: Int, val forced: Boolean, val discarded: Boolean)

    /** frames accepted since [reset] */
    var frames = 0
        private set

    /** inside a sentence (possibly in its trailing silence) */
    var inSpeech = false
        private set

    /** first frame of the current sentence, valid while [inSpeech] */
    var startFrame = 0
        private set

    /** first frame of the trailing silence of the current sentence, -1 while voiced */
    private var silenceStart = -1

    /** frames scoring at least [onset] in the current sentence */
    private var voicedFrames = 0

    /** the current sentence is the rest of one cut at [hardMaxFrames] */
    private var continuation = false

    /** inside a sentence and not in its trailing silence: someone is talking right now */
    val voicedNow: Boolean
        get() = inSpeech && silenceStart < 0

    /** frames of the current sentence that scored as speech */
    val voicedSoFar: Int
        get() = if (inSpeech) voicedFrames else 0

    fun reset() {
        frames = 0
        inSpeech = false
        startFrame = 0
        silenceStart = -1
        voicedFrames = 0
        continuation = false
    }

    /** @return the sentence this frame finished, if any */
    fun accept(probability: Float): Segment? {
        val i = frames++
        if (!inSpeech) {
            if (probability >= onset) {
                inSpeech = true
                startFrame = i
                silenceStart = -1
                voicedFrames = 1
                continuation = false
            }
            return null
        }
        if (probability >= onset) {
            silenceStart = -1
            voicedFrames++
        } else if (probability < offset && silenceStart < 0) {
            silenceStart = i
        }
        val length = i + 1 - startFrame
        val needSilence = if (length >= softMaxFrames) shortSilenceFrames else minSilenceFrames
        if (silenceStart >= 0 && i + 1 - silenceStart >= needSilence) {
            inSpeech = false
            return finish(silenceStart, forced = false)
        }
        if (length >= hardMaxFrames) {
            val silent = silenceStart >= 0
            val segment = finish(if (silent) silenceStart else i + 1, forced = true)
            // the rest goes on as a new sentence starting right after the cut
            startFrame = i + 1
            voicedFrames = 0
            silenceStart = if (silent) i + 1 else -1
            continuation = true
            return segment
        }
        return null
    }

    /**
     * Ends the current sentence, if any, at the end of the audio seen so far. Used when the user
     * stops: a one-syllable answer (好, 嗯, 对) followed right away by the stop button may not
     * have reached [minSpeechFrames] yet, so half of it is enough here.
     */
    fun flush(): Segment? {
        if (!inSpeech) return null
        inSpeech = false
        val end = if (silenceStart >= 0) silenceStart else frames
        return finish(end, forced = false, minVoiced = (minSpeechFrames / 2).coerceAtLeast(1))
    }

    private fun finish(endFrame: Int, forced: Boolean, minVoiced: Int = minSpeechFrames): Segment {
        // the tail of a cut sentence may well be a single short syllable: keep it
        val need = if (continuation) 1 else minVoiced
        val discarded = voicedFrames < need || endFrame <= startFrame
        return Segment(startFrame, endFrame, forced, discarded)
    }
}
