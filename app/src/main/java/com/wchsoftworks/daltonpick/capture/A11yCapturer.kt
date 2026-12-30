package com.wchsoftworks.daltonpick.capture

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.view.Display

/** Backend A: AccessibilityService.takeScreenshot (API 30+). No per-session consent dialog. */
class A11yCapturer(private val service: AccessibilityService) : ScreenCapturer {
    override val name = "A11y"

    /** Android 11 allows one screenshot a second, Android 12 and later three. */
    private val minIntervalMs = if (Build.VERSION.SDK_INT == Build.VERSION_CODES.R) 1000L else 333L
    private var lastAccepted: Long? = null

    override fun waitBeforeCaptureMs(): Long {
        val last = lastAccepted ?: return 0L
        return (last + minIntervalMs + INTERVAL_MARGIN_MS - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
    }

    /** The system takes the screenshot now, so it is always newer than the hidden overlay. */
    override fun capture(hiddenAt: Long, lensWasShowing: Boolean, onResult: (Result<Snapshot>) -> Unit) {
        val start = SystemClock.elapsedRealtime()
        val previous = lastAccepted
        lastAccepted = start
        service.takeScreenshot(
            Display.DEFAULT_DISPLAY,
            service.mainExecutor,
            object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                    val buffer = result.hardwareBuffer
                    val software = try {
                        val hardware = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                        hardware?.copy(Bitmap.Config.ARGB_8888, false).also { hardware?.recycle() }
                    } finally {
                        buffer.close()
                    }
                    if (software == null) {
                        onResult(Result.failure(CaptureException(CaptureException.Reason.OTHER, "could not read screenshot")))
                    } else {
                        onResult(Result.success(Snapshot(software, SystemClock.elapsedRealtime() - start, name)))
                    }
                }

                override fun onFailure(errorCode: Int) {
                    // A refused request doesn't restart the system's interval.
                    if (errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT && lastAccepted == start) {
                        lastAccepted = previous
                    }
                    onResult(Result.failure(toException(errorCode)))
                }
            },
        )
    }

    private fun toException(code: Int) = when (code) {
        AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT ->
            CaptureException(CaptureException.Reason.TOO_SOON, "too soon after the last capture")
        AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS ->
            CaptureException(CaptureException.Reason.NO_ACCESS, "no screenshot access")
        AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR ->
            CaptureException(CaptureException.Reason.OTHER, "internal error")
        AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY ->
            CaptureException(CaptureException.Reason.OTHER, "invalid display")
        else -> CaptureException(CaptureException.Reason.OTHER, "error $code")
    }

    private companion object {
        /** The system's clock starts a little after our call. */
        const val INTERVAL_MARGIN_MS = 30L
    }
}
