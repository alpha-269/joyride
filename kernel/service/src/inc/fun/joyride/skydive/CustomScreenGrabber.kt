package inc.`fun`.joyride.skydive

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Captures on-demand scaled JPEG screenshots from MediaProjection for vision-capable APIs. */
internal class CustomScreenGrabber(
    private val context: Context,
    private val permissionIntent: Intent,
    private var width: Int,
    private var height: Int,
    private val onStopped: () -> Unit,
) : AutoCloseable {
    private val thread = HandlerThread("Joyride-ScreenGrabber").apply { start() }
    private val handler = Handler(thread.looper)
    private val densityDpi = context.resources.displayMetrics.densityDpi
    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    @Volatile private var closed = false
    @Volatile private var frameWaiter: CountDownLatch? = null

    private val callback = object : MediaProjection.Callback() {
        override fun onStop() {
            if (!closed) onStopped()
        }
    }

    fun start() {
        val manager = context.getSystemService(MediaProjectionManager::class.java)
            ?: error("MediaProjectionManager unavailable")
        val proj = manager.getMediaProjection(Activity.RESULT_OK, permissionIntent)
            ?: error("Could not open MediaProjection")
        projection = proj
        proj.registerCallback(callback, handler)
        val r = createReader(width, height)
        reader = r
        display = proj.createVirtualDisplay(
            "Joyride-Agent",
            width,
            height,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            r.surface,
            null,
            handler,
        )
    }

    private fun createReader(w: Int, h: Int): ImageReader =
        ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2).apply {
            setOnImageAvailableListener({ frameWaiter?.countDown() }, handler)
        }

    fun resize(nextW: Int, nextH: Int) {
        if (closed || (nextW == width && nextH == height)) return
        handler.post {
            if (closed) return@post
            width = nextW
            height = nextH
            val old = reader
            val next = createReader(nextW, nextH)
            reader = next
            display?.resize(nextW, nextH, densityDpi)
            display?.surface = next.surface
            old?.close()
        }
    }

    fun captureJpegBase64(quality: Int = 78): String? {
        if (closed) return null
        val r = reader ?: return null
        var image = r.acquireLatestImage()
        if (image == null) {
            val latch = CountDownLatch(1)
            frameWaiter = latch
            latch.await(900, TimeUnit.MILLISECONDS)
            frameWaiter = null
            image = r.acquireLatestImage()
        }
        val img = image ?: return null
        return try {
            encodeJpeg(img, quality)
        } finally {
            img.close()
        }
    }

    private fun encodeJpeg(image: Image, quality: Int): String? {
        val plane = image.planes.firstOrNull() ?: return null
        val w = image.width
        val h = image.height
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        if (w <= 0 || h <= 0 || pixelStride <= 0) return null
        val rowPadding = (rowStride - pixelStride * w).coerceAtLeast(0)
        val paddedW = w + rowPadding / pixelStride
        val raw = Bitmap.createBitmap(paddedW, h, Bitmap.Config.ARGB_8888)
        var cropped: Bitmap? = null
        return try {
            raw.copyPixelsFromBuffer(plane.buffer)
            val target = if (paddedW != w) {
                Bitmap.createBitmap(raw, 0, 0, w, h).also { cropped = it }
            } else raw
            val out = ByteArrayOutputStream()
            target.compress(Bitmap.CompressFormat.JPEG, quality, out)
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } finally {
            cropped?.recycle()
            raw.recycle()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        frameWaiter?.countDown()
        handler.post {
            runCatching { display?.release() }
            runCatching { reader?.close() }
            runCatching { projection?.unregisterCallback(callback) }
            runCatching { projection?.stop() }
            display = null
            reader = null
            projection = null
            thread.quitSafely()
        }
    }
}
