package com.wchsoftworks.daltonpick.capture

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ScreenDiffTest {
    private val width = 1080
    private val height = 2400
    private val lens = Area(400, 1000, 760, 1500)

    /** White page with a 200 px colored tile every 300 px, scrolled by [scroll]. */
    private fun page(scroll: Int) = ScreenDiff.Pixels { x, y ->
        if (x in 100 until 900 && (y + scroll) % 300 < 200) 0x00FFFF else 0xFFFFFF
    }

    /** [under], with [color] drawn over [area]. */
    private fun over(under: ScreenDiff.Pixels, area: Area, color: Int) = ScreenDiff.Pixels { x, y ->
        if (x >= area.left && x < area.right && y >= area.top && y < area.bottom) color else under.at(x, y)
    }

    private fun moved(before: ScreenDiff.Pixels, now: ScreenDiff.Pixels) =
        ScreenDiff.moved(width, height, listOf(lens), before, now)

    @Test
    fun `an unchanged screen has not moved`() {
        assertFalse(moved(page(0), page(0)))
    }

    @Test
    fun `the lens itself does not count`() {
        assertFalse(moved(page(0), over(page(0), lens, 0x202020)))
    }

    @Test
    fun `a scroll counts, even a short one`() {
        assertTrue(moved(page(0), page(500)))
        assertTrue(moved(page(0), page(12)))
    }

    @Test
    fun `a clock tick or a text cursor does not count`() {
        assertFalse(moved(page(0), over(page(0), Area(60, 30, 100, 70), 0x000000)))
        assertFalse(moved(page(0), over(page(0), Area(950, 800, 956, 860), 0x000000)))
    }

    @Test
    fun `alpha and rounding do not count`() {
        assertFalse(moved({ _, _ -> 0x808080 }, { _, _ -> 0xFF828080.toInt() }))
    }
}
