/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 capsopasme
 */
package io.github.capsopasme.audioinput.asr

/**
 * Growable 16 bit PCM buffer with cheap append and drop-from-front. The samples stay int16 (what
 * the microphone delivers and what TEN VAD scores) and are converted to floats only for the
 * recognizer, one sentence at a time. Contents are contiguous, so a range can be handed to native
 * code as [array] + [offsetOf].
 */
internal class PcmBuffer(initialCapacity: Int = VoiceProtocol.SAMPLE_RATE * 4) {
    /** backing storage, valid from [offsetOf] (0) for [size] samples; replaced when it grows */
    var array = ShortArray(initialCapacity)
        private set
    private var start = 0
    var size = 0
        private set

    /** index into [array] of sample [i] */
    fun offsetOf(i: Int): Int = start + i

    private fun ensureRoom(n: Int) {
        if (start + size + n <= array.size) return
        if (size + n <= array.size / 2) {
            // compact
            System.arraycopy(array, start, array, 0, size)
        } else {
            val bigger = ShortArray(maxOf(array.size * 2, size + n))
            System.arraycopy(array, start, bigger, 0, size)
            array = bigger
        }
        start = 0
    }

    fun append(src: ShortArray) {
        ensureRoom(src.size)
        System.arraycopy(src, 0, array, start + size, src.size)
        size += src.size
    }

    /** samples [from, to) converted to [-1, 1), as the recognizer wants them */
    fun toFloats(from: Int, to: Int): FloatArray {
        require(from in 0..to && to <= size) { "range $from..$to outside 0..$size" }
        val out = FloatArray(to - from)
        val base = start + from
        for (i in out.indices) out[i] = array[base + i] / 32768f
        return out
    }

    fun dropFront(n: Int) {
        val k = n.coerceIn(0, size)
        start += k
        size -= k
        if (size == 0) start = 0
    }

    fun clear() {
        start = 0
        size = 0
    }
}
