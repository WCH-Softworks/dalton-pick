package com.wchsoftworks.daltonpick.overlay

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SettleWatchTest {
    private val watch = SettleWatch()

    @Test
    fun `frames count only after a touch outside the lens`() {
        assertFalse(watch.frame(1000))
        watch.touched(1000)
        assertTrue(watch.frame(1016))
        watch.stop()
        assertFalse(watch.frame(1032))
    }

    @Test
    fun `a refresh in the middle of a slow scroll needs another`() {
        watch.touched(1000)
        for (t in 1016L..1690L step 16) watch.frame(t)
        assertTrue(watch.refreshing(1700))
    }

    @Test
    fun `a refresh after the screen settled is the last`() {
        watch.touched(1000)
        for (t in 1016L..1200L step 16) watch.frame(t)
        assertFalse(watch.refreshing(1700))
    }

    @Test
    fun `scrolling on after a pause counts again`() {
        watch.touched(1000)
        assertFalse(watch.refreshing(1700))
        watch.ownDrawing(1800)
        assertTrue(watch.frame(2500))
    }

    @Test
    fun `the overlay's own frames do not count`() {
        watch.touched(1000)
        watch.ownDrawing(1100, forMs = 300)
        assertFalse(watch.frame(1110))
        assertFalse(watch.frame(1400 + SettleWatch.OWN_FRAME_MS - 1))
        assertTrue(watch.frame(1400 + SettleWatch.OWN_FRAME_MS))
    }

    @Test
    fun `a video cannot make the lens refresh forever`() {
        watch.touched(0)
        var refreshes = 0
        for (t in 1L..60_000L step 16) {
            if (watch.frame(t) && t % 400 < 16) {
                watch.refreshing(t)
                refreshes++
            }
        }
        assertEquals(SettleWatch.MAX_REFRESHES, refreshes)

        watch.touched(100_000)
        assertFalse(watch.frame(100_000 + SettleWatch.WATCH_MS))
    }
}
