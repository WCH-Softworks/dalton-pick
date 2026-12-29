package com.wchsoftworks.daltonpick.capture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.WindowManager

/**
 * Backend B: MediaProjection mirrored into an ImageReader.
 *
 * The virtual display only produces frames when the screen changes, so we keep the newest
 * frame around. Hiding the overlay before a capture changes the screen, which delivers a
 * fresh frame without the lens in it. On a busy phone that frame can come late, so a capture waits
 * for it rather than take the last frame, which would show the lens itself.
 */
class ProjectionCapturer(private val context: Context, private val projection: MediaProjection) : ScreenCapturer {
    override val name = "Projection"

    private val thread = HandlerThread("DaltonPick-capture").apply { start() }
    private val handler = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())

    private fun screenBounds() = context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
    private val bounds = screenBounds()
    private var width = bounds.width()
    private var height = bounds.height()

    private var reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
    private val display: VirtualDisplay?

    // Only touched on [handler]'s thread.
    private var latest: Image? = null
    private var latestAt = 0L
    private var pending: Pending? = null

    private class Pending(val start: Long, val hiddenAt: Long, val onResult: (Result<Snapshot>) -> Unit)

    init {
        listenTo(reader)
        display = projection.createVirtualDisplay(
            "DaltonPick",
            width,
            height,
            context.resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler,
        )
    }

    @Volatile
    private var frameListener: (() -> Unit)? = null

    override fun setFrameListener(listener: (() -> Unit)?) {
        frameListener = listener
    }

    private fun listenTo(reader: ImageReader) {
        reader.setOnImageAvailableListener({ r ->
            val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            latest?.close()
            latest = image
            latestAt = SystemClock.uptimeMillis()
            pending?.takeIf { latestAt >= it.hiddenAt }?.let {
                pending = null
                deliver(image, it.start, it.onResult)
            }
            frameListener?.invoke()
        }, handler)
    }

    /**
     * Rotation: the virtual display can only be resized in place (Android 14+ allows one display per
     * projection), so swap in a reader of the new size and drop the stale frame.
     */
    override fun onScreenChanged() {
        handler.post {
            val b = screenBounds()
            if (b.width() == width && b.height() == height) return@post
            width = b.width()
            height = b.height()
            latest?.close()
            latest = null
            val old = reader
            reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
            listenTo(reader)
            display?.resize(width, height, context.resources.displayMetrics.densityDpi)
            display?.surface = reader.surface
            old.close()
        }
    }

    override fun capture(hiddenAt: Long, lensWasShowing: Boolean, onResult: (Result<Snapshot>) -> Unit) {
        val start = SystemClock.elapsedRealtime()
        if (released) {
            main.post { onResult(Result.failure(CaptureException(CaptureException.Reason.NO_ACCESS, "screen recording stopped"))) }
            return
        }
        handler.post {
            val image = latest
            if (image != null && latestAt >= hiddenAt) {
                deliver(image, start, onResult)
            } else {
                val request = Pending(start, hiddenAt, onResult)
                pending = request
                handler.postDelayed({
                    if (pending === request) {
                        pending = null
                        val old = latest
                        if (old != null && !lensWasShowing) {
                            deliver(old, start, onResult)
                        } else {
                            val reason = if (old == null) CaptureException.Reason.OTHER else CaptureException.Reason.NOT_REDRAWN
                            main.post { onResult(Result.failure(CaptureException(reason, "no new frame from the screen yet"))) }
                        }
                    }
                }, FRAME_TIMEOUT_MS)
            }
        }
    }

    override fun movedSince(snapshot: Snapshot, overlay: List<Area>, onResult: (Boolean) -> Unit) {
        val posted = handler.post {
            val image = latest
            val old = snapshot.bitmap
            val moved = image != null && image.width == old.width && image.height == old.height && runCatching {
                val plane = image.planes[0]
                val bytes = plane.buffer
                ScreenDiff.moved(old.width, old.height, overlay, before = old::getPixel) { x, y ->
                    val i = y * plane.rowStride + x * plane.pixelStride
                    (bytes[i].toInt() and 0xFF shl 16) or (bytes[i + 1].toInt() and 0xFF shl 8) or (bytes[i + 2].toInt() and 0xFF)
                }
            }.getOrDefault(false)
            main.post { onResult(moved) }
        }
        if (!posted) onResult(false)
    }

    private fun deliver(image: Image, start: Long, onResult: (Result<Snapshot>) -> Unit) {
        val result = runCatching { Snapshot(image.toBitmap(), SystemClock.elapsedRealtime() - start, name) }
        main.post { onResult(result) }
    }

    private fun Image.toBitmap(): Bitmap {
        val plane = planes[0]
        val buffer = plane.buffer.apply { rewind() }
        val paddedWidth = plane.rowStride / plane.pixelStride
        val padded = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
        padded.copyPixelsFromBuffer(buffer)
        if (paddedWidth == width) return padded
        return Bitmap.createBitmap(padded, 0, 0, width, height).also { padded.recycle() }
    }

    @Volatile
    private var released = false

    override fun release() {
        if (released) return
        released = true
        handler.post {
            latest?.close()
            latest = null
            display?.release()
            reader.close()
            thread.quitSafely()
        }
        projection.stop()
    }

    companion object {
        private const val FRAME_TIMEOUT_MS = 500L
    }
}
