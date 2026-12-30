package com.wchsoftworks.daltonpick.capture

import kotlin.math.abs

/** A rectangle of screen pixels; right and bottom are exclusive. */
data class Area(val left: Int, val top: Int, val right: Int, val bottom: Int)

/**
 * Tells whether the app underneath moved between two pictures of the screen, looking only at a grid
 * of pixels outside our own overlay. A clock tick or a blinking text cursor is too small to count;
 * a scroll changes far more than that.
 */
object ScreenDiff {
    fun interface Pixels {
        /** Color of a pixel; the top 8 bits (alpha) are ignored. */
        fun at(x: Int, y: Int): Int
    }

    fun moved(width: Int, height: Int, overlay: List<Area>, before: Pixels, now: Pixels): Boolean {
        var looked = 0
        var changed = 0
        for (y in STEP / 2 until height step STEP) {
            val hidden = overlay.filter { y >= it.top && y < it.bottom }
            for (x in STEP / 2 until width step STEP) {
                if (hidden.any { x >= it.left && x < it.right }) continue
                looked++
                if (differs(before.at(x, y), now.at(x, y))) changed++
            }
        }
        return changed > looked * MIN_CHANGED
    }

    private fun differs(a: Int, b: Int) =
        abs((a shr 16 and 0xFF) - (b shr 16 and 0xFF)) > TOLERANCE ||
            abs((a shr 8 and 0xFF) - (b shr 8 and 0xFF)) > TOLERANCE ||
            abs((a and 0xFF) - (b and 0xFF)) > TOLERANCE

    private const val STEP = 6
    private const val TOLERANCE = 6

    /** Share of the pixels looked at. */
    private const val MIN_CHANGED = 0.002
}
