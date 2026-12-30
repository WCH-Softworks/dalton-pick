package com.wchsoftworks.daltonpick.overlay

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.TileService
import android.view.Display
import android.widget.Toast
import com.wchsoftworks.daltonpick.OverlayNotification
import com.wchsoftworks.daltonpick.R
import com.wchsoftworks.daltonpick.ToggleTileService
import com.wchsoftworks.daltonpick.capture.ScreenCapturer
import com.wchsoftworks.daltonpick.settings.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * What a host (the accessibility service, or the MediaProjection service) runs: an
 * [OverlayController] driven by the settings flow, plus the persistent notification and the
 * Quick Settings tile state. Hosts differ only in [windowType] and [capturer].
 */
class OverlayRuntime(
    private val context: Context,
    windowType: Int,
    private val capturer: ScreenCapturer,
    private val withStopAction: Boolean,
    /** This runtime ended on its own (replaced by another host, or its windows were refused): stop the host. */
    private val onEnded: () -> Unit = {},
) {
    private val repo = SettingsRepository.get(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var stopped = false
    private val controller = OverlayController(
        context,
        windowType,
        capturer,
        persist = { transform -> scope.launch { repo.update(transform) } },
        onWindowsLost = {
            Toast.makeText(context, R.string.overlay_lost, Toast.LENGTH_LONG).show()
            stop()
            onEnded()
        },
    )

    private val main = Handler(Looper.getMainLooper())
    private val displays = context.getSystemService(DisplayManager::class.java)
    private var rotation = currentRotation()
    private val redock = Runnable { controller.redockTab() }

    private fun currentRotation() = displays.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: 0

    /**
     * Turning the phone straight from one sideways position to the other keeps the screen's size and
     * orientation, so hosts get no configuration change, but a navigation bar switches sides.
     */
    private val rotationListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            val now = currentRotation()
            if (now == rotation) return
            rotation = now
            controller.onScreenChanged()
            // The bars can take their new places a little after the display reports the turn.
            main.removeCallbacks(redock)
            main.postDelayed(redock, BARS_MOVED_MS)
        }
    }

    fun start() {
        // Only one host at a time: turning on the accessibility service retires the fallback.
        active?.let {
            it.stop()
            it.onEnded()
        }
        active = this
        displays.registerDisplayListener(rotationListener, main)
        runningHost.value = capturer.name
        scope.launch {
            combine(repo.flow, cameraInFront) { settings, paused -> settings to paused }.collect { (settings, paused) ->
                controller.apply(settings, paused)
                context.getSystemService(NotificationManager::class.java)
                    .notify(OverlayNotification.ID, OverlayNotification.build(context, settings.tabVisible, withStopAction))
                refreshTile(context)
            }
        }
    }

    fun onScreenChanged() = controller.onScreenChanged()

    fun onScrolled(dx: Int, dy: Int, scrollY: Int, source: CharSequence?) = controller.onScrolled(dx, dy, scrollY, source)

    fun onWindowChanged() = controller.onWindowChanged()

    fun stop() {
        if (stopped) return
        stopped = true
        if (active === this) {
            active = null
            runningHost.value = null
        }
        displays.unregisterDisplayListener(rotationListener)
        main.removeCallbacks(redock)
        scope.cancel()
        controller.destroy()
        capturer.release()
        context.getSystemService(NotificationManager::class.java).cancel(OverlayNotification.ID)
        refreshTile(context)
    }

    companion object {
        private const val BARS_MOVED_MS = 500L

        /** The running host, or null when neither backend is up. The tile and main screen read this. */
        @Volatile
        var active: OverlayRuntime? = null
            private set

        /** The running host's capture backend ([ScreenCapturer.name]), or null; the main app watches this. */
        val runningHost = MutableStateFlow<String?>(null)

        /** Camera mode is in front: the edge tab steps aside, since a screen lens over the camera lens helps no one. */
        val cameraInFront = MutableStateFlow(false)

        fun refreshTile(context: Context) {
            TileService.requestListeningState(context, ComponentName(context, ToggleTileService::class.java))
        }
    }
}
