package com.tigercode.tencentcollector

import org.junit.Assert.assertEquals
import org.junit.Test

class LabelCacheTest {
    private val cache = LabelCache(capacity = 2)
    private var calls = 0
    private fun read(pixels: IntArray) = cache.read(pixels) { Reader.Read((++calls).toString(), .98f) }

    @Test fun exactPixelsOnlyAndNoReuseBetweenStations() {
        val a = intArrayOf(1, 2)
        assertEquals(read(a), read(a.copyOf()))
        assertEquals(1, calls)
        read(intArrayOf(1, 3))
        assertEquals(2, calls)
        cache.clear()
        read(a)
        assertEquals(3, calls)
    }

    @Test fun hashCollisionDoesNotReuseAStatus() {
        val a = intArrayOf(0, 31)
        val b = intArrayOf(1, 0)
        assertEquals(a.contentHashCode(), b.contentHashCode())
        read(a)
        assertEquals("2", read(b).value)
    }

    @Test fun evictsLeastRecentlyUsedAndSkipsWideCrops() {
        val a = intArrayOf(1)
        val b = intArrayOf(2)
        read(a); read(b); read(a); read(intArrayOf(3)); read(a); read(b)
        assertEquals(4, calls)
        val wide = IntArray(321 * 48)
        read(wide); read(wide)
        assertEquals(6, calls)
    }
}
