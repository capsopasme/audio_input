/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 capsopasme
 */
package io.github.capsopasme.audioinput.asr

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class PcmBufferTest {

    private fun ramp(from: Int, n: Int) = ShortArray(n) { (from + it).toShort() }

    /** what the buffer holds, read the way native code does: array + offsetOf */
    private fun contents(b: PcmBuffer) = ShortArray(b.size) { b.array[b.offsetOf(it)] }

    @Test
    fun appendDropAndGrowKeepOrder() {
        val b = PcmBuffer(initialCapacity = 8)
        b.append(ramp(0, 5))
        b.dropFront(3)
        b.append(ramp(5, 6)) // compacts or grows
        assertArrayEquals(ramp(3, 8), contents(b))
        b.append(ramp(11, 20)) // grows
        assertEquals(28, b.size)
        assertArrayEquals(ramp(3, 28), contents(b))
        b.dropFront(100)
        assertEquals(0, b.size)
        b.append(ramp(7, 3))
        assertArrayEquals(ramp(7, 3), contents(b))
    }

    @Test
    fun toFloatsConvertsTheRange() {
        val b = PcmBuffer(initialCapacity = 4)
        b.append(shortArrayOf(-32768, 0, 16384, 32767))
        b.dropFront(1)
        assertArrayEquals(floatArrayOf(0f, 0.5f), b.toFloats(0, 2), 0f)
        assertArrayEquals(floatArrayOf(32767 / 32768f), b.toFloats(2, 3), 0f)
        assertEquals(0, b.toFloats(1, 1).size)
    }

    @Test(expected = IllegalArgumentException::class)
    fun toFloatsRejectsOutOfRange() {
        val b = PcmBuffer(initialCapacity = 4)
        b.append(ramp(0, 3))
        b.toFloats(1, 4)
    }

    @Test
    fun clearEmptiesTheBuffer() {
        val b = PcmBuffer(initialCapacity = 4)
        b.append(ramp(0, 3))
        b.clear()
        assertEquals(0, b.size)
        b.append(ramp(9, 2))
        assertArrayEquals(ramp(9, 2), contents(b))
    }
}
