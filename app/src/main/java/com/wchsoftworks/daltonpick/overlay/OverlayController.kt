package com.wchsoftworks.daltonpick.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.PixelFormat
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings.Global
import android.util.Log
import android.view.Choreographer
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.view.accessibility.AccessibilityManager
import android.widget.TextView
import android.widget.Toast
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import com.wchsoftworks.daltonpick.R
import com.wchsoftworks.daltonpick.capture.Area
import com.wchsoftworks.daltonpick.capture.CaptureException
import com.wchsoftworks.daltonpick.capture.ScreenCapturer
import com.wchsoftworks.daltonpick.capture.Snapshot
import com.wchsoftworks.daltonpick.colorengine.ColorLabel
import com.wchsoftworks.daltonpick.colorengine.ColorLocalization
import com.wchsoftworks.daltonpick.colorengine.HysteresisNamer
import com.wchsoftworks.daltonpick.colorengine.Lang
import com.wchsoftworks.daltonpick.colorengine.Srgb
import com.wchsoftworks.daltonpick.settings.Edge
import com.wchsoftworks.daltonpick.settings.Settings
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.math.roundToInt

/**
 * Owns the overlay windows (edge tab + lens) and the snapshot-on-pull flow (spec §5.2).
 * The same controller runs on either capture backend; only [windowType] and [capturer] differ.
 *
 * All state comes from [apply]: the host feeds it every [Settings] change, and the controller
 * writes back through [persist] (tab position and edge).
 */
class OverlayController(
    private val context: Context,
    private val windowType: Int,
    private val capturer: ScreenCapturer,
    private val persist: ((Settings) -> Settings) -> Unit,
    /** The system refused an overlay window (e.g. "display over other apps" was revoked). */
    private val onWindowsLost: () -> Unit,
) {
    private val wm = context.getSystemService(WindowManager::class.java)
    private val accessibility = context.getSystemService(AccessibilityManager::class.java)
    private val density = context.resources.displayMetrics.density
    private val main = Handler(Looper.getMainLooper())
    private val namer = HysteresisNamer()

    /** The refresh after a touch comes at its fixed time, even if the screen never stops moving (a video). */
    private var touchRefreshPending = false

    private var settings = Settings()

    private val tab = EdgeTabView(context, this)
    private val tabWidthPx = (EdgeTabView.TOUCH_WIDTH_DP * density).toInt()
    private val tabHeightPx = (EdgeTabView.HEIGHT_DP * density).toInt()
    private val tabParams = overlayParams(tabWidthPx, tabHeightPx)
    private var lens: LensView? = null
    private var lensParams: WindowManager.LayoutParams? = null
    private var content: ScreenContent? = null

    private var showing = false
    private var capturing = false
    private var centerX = 0f
    private var centerY = 0f
    private var dragStartX = 0f
    private var dragStartY = 0f
    private var lastAnnounced: String? = null
    private var snapAnimator: ValueAnimator? = null
    private var pullHint: TextView? = null
    private val hidePullHint = Runnable { removePullHint() }

    val tabY: Int get() = tabParams.y
    val lensOpen: Boolean get() = lens != null

    private val screen get() = wm.currentWindowMetrics.bounds
    private val lang get() = Lang.fromTag(context.resources.configuration.locales[0].toLanguageTag())
    private val onRight get() = settings.edge == Edge.RIGHT

    /** Screen minus system bars and display cutouts: where the label and tab must stay. */
    private val safe: Rect
        get() {
            val insets = wm.currentWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            return Rect(insets.left, insets.top, insets.right, insets.bottom)
        }

    /** Screen minus system bars only. Sideways, the lens may cross a cutout band; it just avoids the cutout itself. */
    private val bars: Rect
        get() {
            val insets = wm.currentWindowMetrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars())
            return Rect(insets.left, insets.top, insets.right, insets.bottom)
        }

    /** The camera holes and notches themselves, in screen coordinates. */
    private val cutouts: List<Rect>
        get() = wm.currentWindowMetrics.windowInsets.displayCutout?.boundingRects.orEmpty()

    /** Lens floats this far above the finger while pulling, so the finger doesn't cover it. */
    private val pullOffsetY get() = (settings.lensSizeDp / 2 + 32) * density

    private fun overlayParams(w: Int, h: Int) = WindowManager.LayoutParams(
        w, h, windowType,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        // We place windows in whole-screen coordinates; without this, Android shifts them by a
        // navigation bar on the left (landscape, 3-button navigation).
        fitInsetsTypes = 0
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }

    /** Adds an overlay window; false (and [onWindowsLost]) when the system refuses it. */
    private fun addWindow(view: View, params: WindowManager.LayoutParams): Boolean = try {
        wm.addView(view, params)
        true
    } catch (e: IllegalStateException) {
        // Already added: the window is there, so nothing was refused.
        Log.w(TAG, "window already added", e)
        relayout(view, params)
        true
    } catch (e: RuntimeException) {
        // BadTokenException or SecurityException: the overlay permission is gone.
        Log.w(TAG, "overlay window refused", e)
        onWindowsLost()
        false
    }

    /**
     * Takes a window away, even one added so recently that it isn't attached yet: left alone, that one
     * would still appear. Ignores a window the system has already taken away.
     */
    private fun removeWindow(view: View) {
        try {
            wm.removeView(view)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "window already gone", e)
        }
    }

    /** Moves or resizes a window, ignoring one the system has already taken away. */
    private fun relayout(view: View, params: WindowManager.LayoutParams) {
        try {
            wm.updateViewLayout(view, params)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "window no longer attached", e)
        }
    }

    // --- Settings and lifecycle

    /** [paused]: one of DaltonPick's own screens that has no use for the tab (camera mode) is in front. */
    fun apply(new: Settings, paused: Boolean = false) {
        val old = settings
        settings = new

        if (!new.tabVisible || paused) {
            hide()
            return
        }
        if (!showing) {
            show()
        } else if (new.edge != old.edge) {
            dockTab(animated = false)
        }
        if (new.autoDim != old.autoDim) wakeTab()

        val view = lens ?: return
        if (new.lensSizeDp != old.lensSizeDp || new.showHex != old.showHex || new.showDebug != old.showDebug) {
            rebuildLens()
        } else if (new.zoom != old.zoom || new.sampleSize != old.sampleSize) {
            view.zoom = new.zoom.toFloat()
            view.sampleRadius = new.sampleRadius
            updateSample(view)
        }
    }

    private fun show() {
        if (showing) return
        tab.onRightEdge = onRight
        tabParams.y = tabYFromFraction(settings.tabPosition)
        tabParams.x = dockedX(onRight)
        if (!addWindow(tab, tabParams)) return
        showing = true
        wakeTab()
    }

    private fun hide() {
        if (capturing) {
            captureId++ // drop the pending result
            capturing = false
            main.removeCallbacks(captureTimeout)
        }
        dismissLens(animated = false)
        main.removeCallbacks(dimTab)
        removePullHint()
        snapAnimator?.cancel()
        if (showing) removeWindow(tab)
        showing = false
    }

    fun destroy() {
        hide()
        worker.shutdown()
    }

    /** Rotation, fold or window resize: the snapshot no longer matches the screen. */
    fun onScreenChanged() {
        dismissLens(animated = false)
        capturer.onScreenChanged()
        redockTab()
    }

    /** Puts the tab where its saved position falls on the screen as it is now. */
    fun redockTab() {
        if (!showing) return
        snapAnimator?.cancel()
        tabParams.y = tabYFromFraction(settings.tabPosition)
        tabParams.x = dockedX(onRight)
        relayout(tab, tabParams)
    }

    // --- Edge tab

    /** Beside a navigation bar on that edge, not under it: a screen-recording overlay gets no touches there. */
    private fun dockedX(right: Boolean) = if (right) screen.width() - bars.right - tabWidthPx else bars.left

    private fun tabYRange(): IntRange {
        val s = safe
        val min = s.top
        val max = (screen.height() - s.bottom - tabHeightPx).coerceAtLeast(min)
        return min..max
    }

    private fun tabYFromFraction(fraction: Float) =
        clearOfCutout((fraction * screen.height()).toInt().coerceIn(tabYRange()), dockedX(onRight))

    /**
     * In landscape a camera hole can sit on the tab's edge. Slides the tab just past it, to
     * whichever side is nearer and still on screen.
     */
    private fun clearOfCutout(y: Int, x: Int): Int {
        val range = tabYRange()
        val hole = cutouts.firstOrNull { Rect.intersects(it, Rect(x, y, x + tabWidthPx, y + tabHeightPx)) } ?: return y
        val above = hole.top - tabHeightPx
        val below = hole.bottom
        val options = listOf(above, below).filter { it in range }
        return options.minByOrNull { kotlin.math.abs(it - y) } ?: y
    }

    private fun fractionOf(y: Int) = y.toFloat() / screen.height()

    fun moveTabTo(y: Int) {
        tabParams.y = y.coerceIn(tabYRange())
        relayout(tab, tabParams)
    }

    fun saveTabPosition() {
        settleTab()
        val fraction = fractionOf(tabParams.y)
        persist { it.copy(tabPosition = fraction) }
    }

    /**
     * Click: put the lens away, or open it at screen centre. A touch tap only gets here with the
     * lens open or TalkBack on ([TabGesture.release]); TalkBack's double-tap always does.
     */
    fun tapTab() {
        if (lens != null) {
            dismissLens()
        } else {
            val b = screen
            openLensAt(b.width() / 2f, b.height() / 2f)
        }
    }

    /** A tap that didn't open the lens: say how it opens, for the first few times. */
    fun onTapHinted() {
        if (settings.pullHints >= MAX_PULL_HINTS) return
        showPullHint()
        persist { it.copy(pullHints = it.pullHints + 1) }
    }

    /**
     * A small bubble beside the tab. Drawn in our own overlay rather than as a toast, because Android
     * drops a background app's toasts when its notifications are off, and notifications are optional here.
     */
    private fun showPullHint() {
        removePullHint()
        val pad = (12 * density).toInt()
        val view = TextView(context).apply {
            setText(R.string.tab_pull_hint)
            setTextColor(Color.WHITE)
            textSize = 14f
            maxWidth = (240 * density).toInt()
            setPadding(pad, pad * 2 / 3, pad, pad * 2 / 3)
            background = GradientDrawable().apply {
                setColor(0xE6202020.toInt())
                setStroke(density.toInt().coerceAtLeast(1), 0x59FFFFFF)
                cornerRadius = 16 * density
            }
        }
        view.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        val gap = (4 * density).toInt()
        val params = overlayParams(view.measuredWidth, view.measuredHeight).apply {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            x = if (onRight) dockedX(true) - width - gap else dockedX(false) + tabWidthPx + gap
            y = tabParams.y + (tabHeightPx - height) / 2
        }
        if (!addWindow(view, params)) return
        pullHint = view
        view.alpha = 0f
        view.animate().alpha(1f).setDuration(DIM_FADE_MS).start()
        main.postDelayed(hidePullHint, PULL_HINT_MS)
    }

    private fun removePullHint() {
        main.removeCallbacks(hidePullHint)
        pullHint?.let(::removeWindow)
        pullHint = null
    }

    fun switchEdge() {
        persist { it.copy(edge = if (it.edge == Edge.RIGHT) Edge.LEFT else Edge.RIGHT) }
    }

    fun beginCarry() {
        snapAnimator?.cancel()
    }

    fun carryTabTo(rawX: Float, rawY: Float) {
        tabParams.x = (rawX - tabWidthPx / 2f).toInt().coerceIn(0, screen.width() - tabWidthPx)
        tabParams.y = (rawY - tabHeightPx / 2f).toInt().coerceIn(tabYRange())
        relayout(tab, tabParams)
    }

    /** Snaps to whichever edge is nearer and remembers it. */
    fun endCarry(rawX: Float, rawY: Float) {
        val right = rawX > screen.width() / 2f
        val edge = if (right) Edge.RIGHT else Edge.LEFT
        settings = settings.copy(edge = edge)
        dockTab(animated = true)
        val fraction = fractionOf(tabParams.y)
        settings = settings.copy(tabPosition = fraction)
        persist { it.copy(edge = edge, tabPosition = fraction) }
    }

    /** After a drag along the edge: if the tab ended up under a camera hole, move it clear. */
    private fun settleTab() {
        val y = clearOfCutout(tabParams.y, tabParams.x)
        if (y == tabParams.y) return
        tabParams.y = y
        relayout(tab, tabParams)
    }

    private fun dockTab(animated: Boolean) {
        tab.onRightEdge = onRight
        val target = dockedX(onRight)
        tabParams.y = clearOfCutout(tabParams.y, target)
        snapAnimator?.cancel()
        if (!animated || !animationsEnabled()) {
            tabParams.x = target
            relayout(tab, tabParams)
            return
        }
        snapAnimator = ValueAnimator.ofInt(tabParams.x, target).apply {
            duration = SNAP_MS
            addUpdateListener {
                if (!showing) return@addUpdateListener
                tabParams.x = it.animatedValue as Int
                relayout(tab, tabParams)
            }
            start()
        }
    }

    // --- Auto-dim

    private val dimTab = Runnable {
        tab.animate().alpha(DIMMED_ALPHA).setDuration(DIM_FADE_MS).start()
    }

    /** Full opacity now; dims again after [DIM_AFTER_MS] without interaction (spec §4.1). */
    private fun wakeTab() {
        main.removeCallbacks(dimTab)
        tab.animate().cancel()
        tab.alpha = 1f
        if (settings.autoDim && showing) main.postDelayed(dimTab, DIM_AFTER_MS)
    }

    fun onTabTouched() {
        // Before a pull can start, so the bubble never ends up in the snapshot.
        removePullHint()
        main.removeCallbacks(dimTab)
        tab.animate().cancel()
        tab.alpha = 1f
    }

    fun onTabReleased() = wakeTab()

    // --- Pull

    fun startPull(rawX: Float, rawY: Float) {
        centerX = rawX
        centerY = rawY - pullOffsetY
        takeSnapshot { showLens() }
    }

    private fun openLensAt(x: Float, y: Float) {
        centerX = x
        centerY = y
        takeSnapshot {
            showLens()
            announceSoon()
        }
    }

    fun dragPull(rawX: Float, rawY: Float) {
        centerX = rawX
        centerY = rawY - pullOffsetY
        if (lens != null) placeLens()
    }

    fun endPull() = announceSoon()

    // --- Lens

    /** A finger is on the lens. Automatic refreshes wait for it to lift, so the lens doesn't blink mid-drag. */
    private var lensTouched = false

    fun beginLensDrag() {
        dragStartX = centerX
        dragStartY = centerY
        lensTouched = true
        wakeTab()
    }

    /** [precise] drags never offer the drop zone: that's how to sample right at the edge. */
    fun dragLensBy(dx: Float, dy: Float, precise: Boolean) {
        centerX = dragStartX + dx
        centerY = dragStartY + dy
        placeLens()
        // Fade the lens over the drop zone, so letting go there clearly puts it away.
        lens?.alpha = if (!precise && inDropZone()) DROP_ZONE_ALPHA else 1f
    }

    fun endLensDrag() = announceSoon()

    fun lensTouchEnded() {
        lensTouched = false
        lens?.alpha = 1f
        if (refreshWaiting) {
            refreshWaiting = false
            scheduleRefresh(SETTLE_AFTER_TOUCH_MS)
        }
    }

    /** The lens centre is at the tab's edge: releasing it there puts it away. */
    fun inDropZone(): Boolean {
        val zone = DROP_ZONE_DP * density
        return if (onRight) centerX >= screen.width() - bars.right - zone else centerX <= bars.left + zone
    }

    fun isFlingTowardTab(velocityX: Float): Boolean {
        val threshold = FLING_DP_PER_S * density
        return if (onRight) velocityX > threshold else velocityX < -threshold
    }

    fun refresh() = takeSnapshot { placeLens() }

    // --- Keeping the snapshot current. The app underneath can scroll or change screen while the
    // lens is open (the user lets go of the lens and scrolls), so take a new snapshot once it settles.

    private var refreshWaiting = false

    private val autoRefresh = Runnable {
        when {
            lens == null -> Unit
            lensTouched -> refreshWaiting = true
            capturing -> scheduleRefresh(SETTLE_AFTER_SCROLL_MS)
            else -> {
                touchRefreshPending = false
                refresh()
            }
        }
    }

    // Screen recording only: no scroll events there, but every frame the screen draws is seen. Once
    // frames stop, the newest is compared with the lens's snapshot, leaving out our own windows. So the
    // lens's own redraws never count, and nothing blinks unless the app underneath really moved.

    private val checkMoved = Runnable { refreshIfMoved() }

    private val onFrame = Runnable {
        if (lens != null && !touchRefreshPending) checkMovedSoon()
    }

    private fun checkMovedSoon() {
        main.removeCallbacks(checkMoved)
        main.postDelayed(checkMoved, SETTLE_AFTER_SCROLL_MS)
    }

    private fun refreshIfMoved() {
        if (lens == null || touchRefreshPending) return
        if (capturing || lensTouched) return checkMovedSoon()
        val snap = content?.snapshot ?: return
        pin(snap)
        capturer.movedSince(snap, listOfNotNull(areaOf(tab), lens?.let(::areaOf))) { moved ->
            val current = lens != null && snap === content?.snapshot
            unpin(snap)
            if (!moved || !current || touchRefreshPending) return@movedSince
            if (capturing || lensTouched) checkMovedSoon() else refresh()
        }
    }

    private fun areaOf(view: View): Area {
        val at = IntArray(2).also(view::getLocationOnScreen)
        return Area(at[0], at[1], at[0] + view.width, at[1] + view.height)
    }

    private fun stopWatchingFrames() {
        capturer.setFrameListener(null)
        main.removeCallbacks(onFrame)
        main.removeCallbacks(checkMoved)
    }

    /** The accessibility service saw another app change screen: nothing stitched so far applies. */
    fun onWindowChanged() {
        scheduleRefresh(SETTLE_AFTER_SCROLL_MS)
        startOver()
    }

    /**
     * The accessibility service saw another app scroll. Deltas are in screen pixels, or
     * [UNKNOWN_DELTA] when the app doesn't say (Compose lists). [scrollY] and [source] are only
     * used to measure, in debug builds, whether Compose's scroll positions could stand in.
     */
    fun onScrolled(dx: Int, dy: Int, scrollY: Int, source: CharSequence?) {
        if (debuggable) Log.v(TAG, "scrolled: dx $dx, dy $dy, scrollY $scrollY, $source")
        scheduleRefresh(SETTLE_AFTER_SCROLL_MS)
        val c = content ?: return
        if (dx != UNKNOWN_DELTA && dx != 0) return startOver() // Sideways: the band picture no longer fits.
        scrolling = true
        if (dy == UNKNOWN_DELTA) {
            unknownScrolls++
            if (debuggable) {
                val key = source?.toString() ?: "?"
                lastScrollY.put(key, scrollY)?.let { composeScrollY += scrollY - it }
            }
            return
        }
        if (dy == 0) return
        knownScrolls++
        if (!c.map.hasBand) {
            // No two snapshots lined up yet: guess that everything between the system bars scrolls.
            // A lens over a toolbar may shift wrongly until the first settle snapshot fixes the band.
            val b = bars
            val scale = c.height.toFloat() / screen.height()
            c.map.setBand((b.top * scale).toInt(), c.height - (b.bottom * scale).toInt(), provisional = true)
        }
        shiftBy(dy * c.height.toFloat() / screen.height())
    }

    /** A touch landed outside the lens: probably a scroll or tap on the app underneath. */
    fun onOutsideTouch() {
        if (lens == null) return
        capturer.setFrameListener { main.post(onFrame) }
        touchRefreshPending = true
        scheduleRefresh(SETTLE_AFTER_TOUCH_MS)
    }

    private fun scheduleRefresh(delayMs: Long) {
        if (lens == null) return
        main.removeCallbacks(autoRefresh)
        main.postDelayed(autoRefresh, delayMs)
    }

    // --- Following a scroll before the next snapshot (spec §5.2 step 4). Scroll events give the
    // distance; the lens redraws the band shifted by it, from the snapshot and from content stitched
    // from earlier snapshots. When the settle snapshot arrives, it is lined up with the one before
    // ([ScrollRegistration], off the main thread) to find the band and extend the stitched content.

    private val debuggable = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
    private val worker = Executors.newSingleThreadExecutor()

    /** Bumped whenever stitching starts over; registrations from an older chain are dropped. */
    private var chain = 0

    /** Registrations still running. Until they land, the band's scroll position is unknown: no shift. */
    private var registering = 0

    /** Snapshots the worker (or a pending registration) still reads, and those to recycle after. */
    private val pinned = HashMap<Snapshot, Int>()
    private val doomed = HashSet<Snapshot>()

    /** Scroll events since the last settle: no haptics or announcements until it lands. */
    private var scrolling = false

    /** Rows scrolled since the latest snapshot ([targetShift]) and how far the lens has caught up ([shownShift]). */
    private var targetShift = 0f
    private var shownShift = 0f
    private var shiftAnimator: ValueAnimator? = null
    private var lastScrollAt = 0L
    private var knownScrolls = 0
    private var unknownScrolls = 0

    /** Debug builds: summed Compose scrollY changes, to compare with what registration finds. */
    private var composeScrollY = 0
    private val lastScrollY = HashMap<String, Int>()

    /** Values when the pending capture was taken: later scrolls carry over to the new snapshot. */
    private var shiftAtCapture = 0f
    private var knownAtCapture = 0
    private var unknownAtCapture = 0
    private var composeAtCapture = 0

    /** Events come about every 115 ms; glide between them so the lens moves smoothly, one event behind. */
    private fun shiftBy(rows: Float) {
        targetShift += rows
        val now = SystemClock.uptimeMillis()
        val interval = (now - lastScrollAt).coerceIn(MIN_GLIDE_MS, MAX_GLIDE_MS)
        lastScrollAt = now
        shiftAnimator?.cancel()
        if (!animationsEnabled()) {
            shownShift = targetShift
            redrawLens()
            return
        }
        shiftAnimator = ValueAnimator.ofFloat(shownShift, targetShift).apply {
            duration = interval
            interpolator = LinearInterpolator()
            addUpdateListener {
                shownShift = it.animatedValue as Float
                redrawLens()
            }
            start()
        }
    }

    private fun redrawLens() {
        lens?.let(::updateSample)
    }

    /** Forget the band and the stitched content; the next snapshot becomes the new base. */
    private fun startOver() {
        chain++
        content?.clear()
        resetShift()
        redrawLens()
    }

    private fun resetShift() {
        shiftAnimator?.cancel()
        shiftAnimator = null
        targetShift = 0f
        shownShift = 0f
        knownScrolls = 0
        unknownScrolls = 0
        composeScrollY = 0
        lastScrollY.clear()
        shiftAtCapture = 0f
        knownAtCapture = 0
        unknownAtCapture = 0
        composeAtCapture = 0
    }

    private fun recordCaptureTime() {
        shiftAtCapture = targetShift
        knownAtCapture = knownScrolls
        unknownAtCapture = unknownScrolls
        composeAtCapture = composeScrollY
    }

    /** A new snapshot is in: it replaces the old one, which is then lined up with it. */
    private fun adopt(snap: Snapshot) {
        // The app reported this much scroll between the two snapshots; only trusted when every event had a delta.
        val guess = if (knownAtCapture > 0 && unknownAtCapture == 0) shiftAtCapture.roundToInt() else null
        val composeMoved = if (unknownAtCapture > 0) composeAtCapture else null
        // Scrolls after the capture still apply to the new snapshot.
        shiftAnimator?.cancel()
        targetShift -= shiftAtCapture
        shownShift = targetShift
        knownScrolls -= knownAtCapture
        unknownScrolls -= unknownAtCapture
        composeScrollY -= composeAtCapture
        shiftAtCapture = 0f
        knownAtCapture = 0
        unknownAtCapture = 0
        composeAtCapture = 0
        scrolling = false

        val c = content
        val previous: Snapshot?
        if (c == null || lens == null || c.width != snap.bitmap.width || c.height != snap.bitmap.height) {
            c?.let {
                it.clear()
                release(it.snapshot)
            }
            content = ScreenContent(snap)
            chain++
            previous = null
        } else {
            previous = c.snapshot
            c.replace(snap)
        }
        register(previous, snap, guess, composeMoved)
        previous?.let(::release)
    }

    private fun register(previous: Snapshot?, snap: Snapshot, guess: Int?, composeMoved: Int?) {
        val gen = chain
        pin(snap)
        previous?.let(::pin)
        registering++
        try {
            worker.execute {
                val hashes = rowHashes(snap.bitmap)
                val base = workerHashes.takeIf { workerChain == gen && previous != null }
                val result = base?.let { ScrollRegistration.register(it, hashes, guess) }
                workerChain = gen
                workerHashes = hashes
                main.post { onRegistered(gen, previous, snap, result, guess, composeMoved) }
            }
        } catch (e: RejectedExecutionException) {
            // Destroyed meanwhile.
            onRegistered(gen, previous, snap, null, guess, composeMoved)
        }
    }

    // Worker thread only: the hashes of the last snapshot it saw, and its chain.
    private var workerChain = -1
    private var workerHashes: IntArray? = null

    private fun onRegistered(
        gen: Int,
        previous: Snapshot?,
        snap: Snapshot,
        result: ScrollRegistration.Result?,
        guess: Int?,
        composeMoved: Int?,
    ) {
        registering--
        try {
            val c = content
            if (gen != chain || c == null || result == null) return
            val map = c.map
            when (result) {
                is ScrollRegistration.Shifted -> {
                    val fresh = !map.hasBand || map.provisional || map.stored == 0
                    val pos = map.scrollPos
                    val overlaps = !fresh && result.bandTop < map.bandBottom && result.bandBottom > map.bandTop
                    if (overlaps) {
                        // Same list: the band only grows, as rows that looked fixed turn out to move.
                        map.setBand(minOf(map.bandTop, result.bandTop), maxOf(map.bandBottom, result.bandBottom), provisional = false)
                    } else {
                        map.setBand(result.bandTop, result.bandBottom, provisional = false)
                    }
                    if (fresh && previous != null) c.merge(previous, pos)
                    map.scrollPos = pos + result.offset
                    c.merge(snap, map.scrollPos)
                    // Scroll events arrive up to ~100 ms late, so some reported after the capture
                    // describe movement the snapshot already shows. The images say how much really
                    // moved; take that excess back out of the shift carried over.
                    if (gen == chain && snap === c.snapshot) {
                        val late = (result.offset - (guess ?: 0)).toFloat()
                        val undo = if (late > 0) late.coerceAtMost(maxOf(targetShift, 0f)) else late.coerceAtLeast(minOf(targetShift, 0f))
                        if (undo != 0f) {
                            shiftAnimator?.cancel()
                            targetShift -= undo
                            shownShift = targetShift
                        }
                    }
                    if (debuggable) {
                        Log.d(TAG, "registered: offset ${result.offset}, band ${result.bandTop}–${result.bandBottom}, " +
                            "confidence ${"%.2f".format(result.confidence)}, reported ${guess ?: "-"}, compose scrollY Δ ${composeMoved ?: "-"}")
                    }
                }
                ScrollRegistration.Still -> if (map.hasBand && !map.provisional) c.merge(snap, map.scrollPos)
                is ScrollRegistration.Unrelated -> {
                    if (debuggable) Log.d(TAG, "registered: unrelated, ${result.why} (reported ${guess ?: "-"}, compose scrollY Δ ${composeMoved ?: "-"})")
                    c.clear()
                }
            }
        } finally {
            unpin(snap)
            previous?.let(::unpin)
            redrawLens()
        }
    }

    private fun pin(snap: Snapshot) {
        pinned[snap] = (pinned[snap] ?: 0) + 1
    }

    private fun unpin(snap: Snapshot) {
        val n = (pinned[snap] ?: return) - 1
        if (n > 0) {
            pinned[snap] = n
            return
        }
        pinned.remove(snap)
        if (doomed.remove(snap)) snap.recycle()
    }

    /** Recycles [snap] now, or once nothing reads it any more. */
    private fun release(snap: Snapshot) {
        if (snap in pinned) doomed.add(snap) else snap.recycle()
    }

    fun dismissLens(animated: Boolean = true) {
        val view = lens ?: return
        lens = null
        lensParams = null
        if (capturing) {
            // A refresh nobody will see: drop it, so opening the lens again isn't held up behind it.
            captureId++
            endCapture()
        }
        stopWatchingFrames()
        touchRefreshPending = false
        val old = content
        content = null
        chain++
        resetShift()
        scrolling = false
        namer.reset()
        main.removeCallbacks(announce)
        main.removeCallbacks(autoRefresh)
        refreshWaiting = false
        lensTouched = false
        lastAnnounced = null

        val release = Runnable {
            removeWindow(view)
            old?.let {
                it.clear()
                release(it.snapshot)
            }
        }
        if (animated && showing && animationsEnabled()) {
            view.animate().alpha(0f).scaleX(0.3f).scaleY(0.3f).setDuration(DISMISS_MS)
                .withEndAction(release).start()
        } else {
            view.animate().cancel()
            release.run()
        }
    }

    private fun showLens() {
        if (lens != null) return placeLens()
        val view = LensView(context, this, settings)
        val params = overlayParams(view.windowWidthPx, view.windowHeightPx).apply {
            // One ACTION_OUTSIDE per touch elsewhere: the cue that the app underneath may have moved.
            flags = flags or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        }
        positionLens(view, params)
        if (!addWindow(view, params)) return
        lens = view
        lensParams = params
        updateSample(view)
        animateIn(view)
    }

    /** Settings that change the lens's size or label layout: rebuild it around the same snapshot. */
    private fun rebuildLens() {
        val old = lens ?: return
        old.animate().cancel()
        removeWindow(old)
        lens = null
        lensParams = null
        showLens()
    }

    /** Spring from a small, faded lens to full size (skipped when the user turned animations off). */
    private fun animateIn(view: LensView) {
        if (!animationsEnabled()) return
        view.alpha = 0f
        view.scaleX = 0.25f
        view.scaleY = 0.25f
        view.animate().alpha(1f).setDuration(120).start()
        for (property in arrayOf(DynamicAnimation.SCALE_X, DynamicAnimation.SCALE_Y)) {
            SpringAnimation(view, property, 1f).apply {
                spring.dampingRatio = SpringForce.DAMPING_RATIO_MEDIUM_BOUNCY
                spring.stiffness = SpringForce.STIFFNESS_MEDIUM
                start()
            }
        }
    }

    private fun animationsEnabled() =
        Global.getFloat(context.contentResolver, Global.ANIMATOR_DURATION_SCALE, 1f) > 0f

    private fun placeLens() {
        val view = lens ?: return
        val params = lensParams ?: return
        positionLens(view, params)
        relayout(view, params)
        updateSample(view)
        announceSoon()
    }

    /**
     * Keeps the lens centre on the screen and the whole label clear of the system bars and of any
     * camera cutout. The label goes below the lens unless that would run past the bottom or onto a
     * cutout, then above.
     *
     * Sideways the window only avoids the system bars, not the whole cutout band: in landscape that
     * band runs the full height of the screen, and clamping to it would clip the lens well short of
     * the screen edge.
     */
    private fun positionLens(view: LensView, params: WindowManager.LayoutParams) {
        val bounds = screen
        val s = safe
        val b = bars
        centerX = centerX.coerceIn(0f, bounds.width() - 1f)
        centerY = centerY.coerceIn(0f, bounds.height() - 1f)
        val r = view.lensSizePx / 2f

        val minX = b.left
        val maxX = maxOf(minX, bounds.width() - b.right - view.windowWidthPx)
        params.x = (centerX - view.windowWidthPx / 2f).toInt().coerceIn(minX, maxX)
        view.lensCenterX = centerX - params.x

        val belowTop = (centerY + r + view.gapPx).toInt()
        val aboveTop = (centerY - r - view.gapPx - view.labelHeightPx).toInt()
        val belowOnScreen = belowTop + view.labelHeightPx <= bounds.height() - s.bottom
        val belowFits = belowOnScreen && !hitsCutout(params.x, belowTop, view)
        val aboveFits = aboveTop >= s.top && !hitsCutout(params.x, aboveTop, view)
        view.labelAbove = when {
            belowFits -> false
            aboveFits -> true
            else -> !belowOnScreen // Neither is clear: at least stay on screen.
        }
        params.y = if (view.labelAbove) aboveTop else (centerY - r).toInt()
        view.pivotX = view.lensCenterX
        view.pivotY = view.lensCenterY
    }

    private fun hitsCutout(x: Int, labelTop: Int, view: LensView): Boolean {
        val label = Rect(x, labelTop, x + view.windowWidthPx, labelTop + view.labelHeightPx)
        return cutouts.any { Rect.intersects(it, label) }
    }

    /** Debug builds: where the lens centre was last drawn from, to log changes. */
    private var lastCentreSource = -1

    private fun updateSample(view: LensView) {
        val c = content ?: return
        val snap = c.snapshot
        val bounds = screen
        val bx = (centerX * c.width / bounds.width()).toInt()
        val by = (centerY * c.height / bounds.height()).toInt()
        // Shift only when the lens centre is over the scrolling band: a lens on a toolbar stays put.
        c.map.shift = if (registering == 0 && c.map.inBand(by)) shownShift.roundToInt() else 0
        val rgb = c.sampleSrgb(bx, by, view.sampleRadius)
        if (debuggable) {
            val from = c.map.locate(by)
            if (from != lastCentreSource) Log.v(TAG, "lens centre now from ${arrayOf("snapshot", "stitched buffer", "nothing yet")[from]} · ${c.describe()}")
            lastCentreSource = from
        }
        val label = when {
            snap.looksProtected ->
                ColorLabel(context.getString(R.string.protected_content), context.getString(R.string.protected_content_detail))
            // Scrolled onto content not seen yet: a neutral placeholder until the next snapshot.
            rgb == null -> ColorLabel(UNSEEN_NAME, "")
            else -> ColorLocalization.label(namer.match(rgb), lang)
        }
        val shown = rgb ?: UNSEEN_RGB
        val changed = label.name != view.label?.name
        view.bind(c, bx, by, shown, label, debugLine = "${snap.describe()} · ${c.describe()} · ${Srgb.toHex(shown)}")
        if (changed && settings.haptics && !scrolling) view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    // --- TalkBack: announce the name once the lens has settled, and only if it changed.

    private val announce = Runnable {
        val view = lens ?: return@Runnable
        val label = view.label ?: return@Runnable
        if (label.name == lastAnnounced) return@Runnable
        lastAnnounced = label.name
        @Suppress("DEPRECATION")
        view.announceForAccessibility(view.contentDescription)
    }

    private fun announceSoon() {
        main.removeCallbacks(announce)
        if (accessibility.isTouchExplorationEnabled) main.postDelayed(announce, ANNOUNCE_DEBOUNCE_MS)
    }

    // --- Snapshot-on-pull

    /** Bumped per capture; a result for an older id arrived after the timeout and is dropped. */
    private var captureId = 0

    private fun takeSnapshot(then: () -> Unit) {
        if (capturing) return
        capturing = true
        val id = ++captureId
        // Wait out the system's rate limit with the overlay still showing, rather than hidden.
        val wait = capturer.waitBeforeCaptureMs()
        if (wait > 0) main.postDelayed({ hideAndCapture(id, then) }, wait) else hideAndCapture(id, then)
    }

    private fun hideAndCapture(id: Int, then: () -> Unit) {
        if (id != captureId || !capturing) return
        setOverlayAlpha(0f)
        main.postDelayed(captureTimeout, CAPTURE_TIMEOUT_MS)

        // Once the overlay has drawn itself hidden, wait two frames (plus a short delay) for it to leave the screen.
        whenDrawn { hiddenAt ->
            val choreographer = Choreographer.getInstance()
            choreographer.postFrameCallback {
                choreographer.postFrameCallback {
                    main.postDelayed({ requestCapture(id, then, hiddenAt, retriesLeft = MAX_RETRIES) }, EXTRA_CAPTURE_DELAY_MS)
                }
            }
        }
    }

    /**
     * Calls [then] once the tab and lens have drawn their current state, with the time that happened.
     * On a busy phone that can take longer than a frame or two. If a window never reports (it isn't
     * being drawn), goes ahead after [DRAWN_TIMEOUT_MS] with the time of the call.
     */
    private fun whenDrawn(then: (Long) -> Unit) {
        val asked = SystemClock.uptimeMillis()
        val views = listOfNotNull<View>(tab, lens).filter { it.isAttachedToWindow }
        var left = views.size
        var done = false
        fun finish(at: Long) {
            if (done) return
            done = true
            then(at)
        }
        if (left == 0) return finish(asked)
        for (view in views) {
            // May be called on the render thread.
            view.viewTreeObserver.registerFrameCommitCallback {
                main.post { if (--left == 0) finish(SystemClock.uptimeMillis()) }
            }
            view.invalidate()
        }
        main.postDelayed({ finish(asked) }, DRAWN_TIMEOUT_MS)
    }

    private fun requestCapture(id: Int, then: () -> Unit, hiddenAt: Long, retriesLeft: Int) {
        if (id != captureId || !capturing) return
        recordCaptureTime()
        capturer.capture(hiddenAt, lensWasShowing = lens != null) { result ->
            if (id != captureId || !capturing) {
                result.getOrNull()?.recycle()
                return@capture
            }
            val reason = (result.exceptionOrNull() as? CaptureException)?.reason
            val passing = reason == CaptureException.Reason.TOO_SOON || reason == CaptureException.Reason.NOT_REDRAWN
            if (passing && retriesLeft > 0) {
                // Too soon for the system (rare, given [ScreenCapturer.waitBeforeCaptureMs]), or no new frame yet.
                main.postDelayed({ requestCapture(id, then, hiddenAt, retriesLeft - 1) }, RETRY_DELAY_MS)
                return@capture
            }
            endCapture()
            result.onSuccess { snap ->
                adopt(snap)
                namer.reset()
                Log.i(TAG, "capture ok: ${snap.describe()}")
                then()
            }.onFailure(::showCaptureError)
        }
    }

    /** A capture that never answers must not leave the overlay invisible. */
    private val captureTimeout = Runnable {
        if (!capturing) return@Runnable
        captureId++
        endCapture()
        showCaptureError(CaptureException(CaptureException.Reason.OTHER, "timed out"))
    }

    private fun endCapture() {
        capturing = false
        main.removeCallbacks(captureTimeout)
        setOverlayAlpha(1f)
    }

    private fun showCaptureError(e: Throwable) {
        Log.w(TAG, "capture failed", e)
        val message = if (e is CaptureException && e.reason == CaptureException.Reason.NO_ACCESS) {
            R.string.capture_no_access
        } else {
            R.string.capture_failed
        }
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }

    private fun setOverlayAlpha(alpha: Float) {
        tab.animate().cancel()
        tab.alpha = alpha
        lens?.alpha = alpha
        if (alpha == 1f) wakeTab()
    }

    companion object {
        private const val TAG = "DaltonPick"
        private const val DIM_AFTER_MS = 3000L
        private const val DIM_FADE_MS = 300L
        private const val DIMMED_ALPHA = 0.3f
        private const val SNAP_MS = 160L
        private const val DISMISS_MS = 140L
        private const val ANNOUNCE_DEBOUNCE_MS = 700L
        private const val MAX_PULL_HINTS = 3
        private const val PULL_HINT_MS = 2500L

        /** Scroll events keep coming while content moves; refresh this long after the last one. */
        private const val SETTLE_AFTER_SCROLL_MS = 250L

        /**
         * Without scroll events (fallback host, apps that don't send them), allow for a fling to finish.
         * The fallback host also watches the screen's frames for a scroll that lasts longer ([refreshIfMoved]).
         */
        private const val SETTLE_AFTER_TOUCH_MS = 700L

        private const val DROP_ZONE_DP = 24
        private const val DROP_ZONE_ALPHA = 0.45f
        private const val FLING_DP_PER_S = 1500
        private const val EXTRA_CAPTURE_DELAY_MS = 32L
        private const val DRAWN_TIMEOUT_MS = 250L
        private const val RETRY_DELAY_MS = 350L

        /** Together longer than Android 11's one-second interval. */
        private const val MAX_RETRIES = 3
        private const val CAPTURE_TIMEOUT_MS = 3000L

        /** What scroll events report when the app does not give a distance. */
        const val UNKNOWN_DELTA = -1

        /** Glide between scroll events over about the time between them, within these bounds. */
        private const val MIN_GLIDE_MS = 16L
        private const val MAX_GLIDE_MS = 120L

        /** Name and swatch while the lens is over content not seen yet. */
        private const val UNSEEN_NAME = "…"
        private const val UNSEEN_RGB = 0x404040
    }
}
