package com.wchsoftworks.daltonpick.overlay

/**
 * Decides which newly drawn screen frames mean the app underneath moved, so the lens must refresh
 * once it stops. For hosts with no scroll events (screen recording), where a touch outside the lens
 * is the only other cue and says nothing about when the scroll ends. Times are uptime milliseconds.
 *
 * Our own overlay is on screen too, so its frames have to be told apart ([ownDrawing]). [MAX_REFRESHES]
 * and [WATCH_MS] keep a video or a blinking cursor from making the lens blink forever.
 */
class SettleWatch {
    private var until = 0L
    private var ignoreUntil = 0L
    private var lastFrame = NEVER
    private var refreshesLeft = 0

    /** A finger touched the app underneath: frames from now on may be a scroll. */
    fun touched(now: Long) {
        until = now + WATCH_MS
        lastFrame = NEVER
        refreshesLeft = MAX_REFRESHES
    }

    fun stop() {
        until = 0L
    }

    fun active(now: Long) = now < until && refreshesLeft > 0

    /** The overlay redraws itself for about [forMs]; frames until shortly after are ours. */
    fun ownDrawing(now: Long, forMs: Long = 0L) {
        ignoreUntil = maxOf(ignoreUntil, now + forMs + OWN_FRAME_MS)
    }

    /** The screen drew a frame. True when the app underneath drew it. */
    fun frame(now: Long): Boolean {
        if (!active(now) || now < ignoreUntil) return false
        lastFrame = now
        return true
    }

    /** A refresh starts. True when the screen was still moving, so another has to follow. */
    fun refreshing(now: Long): Boolean {
        if (!active(now)) return false
        refreshesLeft--
        return refreshesLeft > 0 && lastFrame != NEVER && now - lastFrame < QUIET_MS
    }

    companion object {
        /** No new frame for this long: the screen has settled. */
        const val QUIET_MS = 250L
        const val WATCH_MS = 15_000L
        const val MAX_REFRESHES = 5
        const val OWN_FRAME_MS = 150L
        private const val NEVER = -1L
    }
}
