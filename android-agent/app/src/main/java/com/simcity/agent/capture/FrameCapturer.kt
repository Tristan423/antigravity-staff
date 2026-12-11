package com.simcity.agent.capture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import com.simcity.agent.protocol.CaptureOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure JVM math helpers for capture resolution scaling and ImageReader row-stride alignment.
 */
object CaptureMath {
    const val DEFAULT_MAX_SIDE_PX = 720
    const val MIN_CAPTURE_SIDE_PX = 2

    /**
     * Scales physical screen dimensions so the longest side is <= [maxSidePx] while preserving
     * aspect ratio without upscaling. Rounds to even pixel dimensions (>= 2) for VirtualDisplay stability.
     */
    fun computeScaledCaptureSize(
        physWidth: Int,
        physHeight: Int,
        maxSidePx: Int = DEFAULT_MAX_SIDE_PX,
    ): Pair<Int, Int> {
        require(physWidth > 0 && physHeight > 0) {
            "Physical dimensions must be positive: ${physWidth}x${physHeight}"
        }
        require(maxSidePx >= MIN_CAPTURE_SIDE_PX) {
            "maxSidePx must be >= $MIN_CAPTURE_SIDE_PX, got $maxSidePx"
        }

        val longSide = max(physWidth, physHeight)
        val scale = if (longSide > maxSidePx) {
            maxSidePx.toDouble() / longSide.toDouble()
        } else {
            1.0
        }

        val rawW = (physWidth * scale).roundToInt().coerceIn(MIN_CAPTURE_SIDE_PX, maxSidePx)
        val rawH = (physHeight * scale).roundToInt().coerceIn(MIN_CAPTURE_SIDE_PX, maxSidePx)
        return alignEven(rawW, maxSidePx) to alignEven(rawH, maxSidePx)
    }

    /**
     * Computes the row-aligned bitmap width needed for ImageReader copyPixelsFromBuffer:
     * rowPadding = rowStride - pixelStride * width.
     */
    fun computePaddedWidth(width: Int, pixelStride: Int, rowStride: Int): Int {
        require(width > 0) { "width must be positive" }
        require(pixelStride > 0) { "pixelStride must be positive" }
        val rowPadding = rowStride - pixelStride * width
        require(rowPadding >= 0) {
            "rowStride ($rowStride) cannot be smaller than pixelStride * width (${pixelStride * width})"
        }
        return width + rowPadding / pixelStride
    }

    private fun alignEven(value: Int, maxBound: Int): Int {
        val clamped = value.coerceIn(MIN_CAPTURE_SIDE_PX, maxBound)
        return if (clamped % 2 == 0) {
            clamped
        } else {
            (clamped - 1).coerceAtLeast(MIN_CAPTURE_SIDE_PX)
        }
    }
}

data class DisplaySnapshot(
    val physWidth: Int,
    val physHeight: Int,
    val densityDpi: Int,
    val rotationDegrees: Int,
)

data class CapturedFrame(
    val webpBytes: ByteArray,
    val captureWidth: Int,
    val captureHeight: Int,
    val physWidth: Int,
    val physHeight: Int,
    val rotationDegrees: Int,
    val capturedAtMs: Long,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CapturedFrame) return false
        return webpBytes.contentEquals(other.webpBytes) &&
            captureWidth == other.captureWidth &&
            captureHeight == other.captureHeight &&
            physWidth == other.physWidth &&
            physHeight == other.physHeight &&
            rotationDegrees == other.rotationDegrees &&
            capturedAtMs == other.capturedAtMs
    }

    override fun hashCode(): Int {
        var result = webpBytes.contentHashCode()
        result = 31 * result + captureWidth
        result = 31 * result + captureHeight
        result = 31 * result + physWidth
        result = 31 * result + physHeight
        result = 31 * result + rotationDegrees
        result = 31 * result + capturedAtMs.hashCode()
        return result
    }
}

/**
 * Manages a long-lived low-resolution VirtualDisplay + ImageReader session and performs
 * on-demand single-frame WebP encoding on Dispatchers.IO.
 *
 * Strictly obeys Android 14+ MediaProjection red lines (SPEC Section 3.2):
 * - Registers MediaProjection.Callback BEFORE createVirtualDisplay().
 * - Calls createVirtualDisplay() ONCE per authorized session and resizes in place on orientation change.
 * - Uses RGBA_8888 with maxImages = 2 and NO high-frequency OnImageAvailableListener.
 * - Computes rowPadding = rowStride - pixelStride * width and always closes Image in finally.
 */
class FrameCapturer(
    private val context: Context,
    private val onProjectionStopped: () -> Unit,
) {
    private val captureMutex = Mutex()
    private val stateLock = Any()

    private var callbackThread: HandlerThread? = null
    private var callbackHandler: Handler? = null
    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    @Volatile
    private var currentCaptureWidth: Int = 0

    @Volatile
    private var currentCaptureHeight: Int = 0

    @Volatile
    private var active: Boolean = false

    val isActive: Boolean
        get() = active

    val captureWidth: Int
        get() = currentCaptureWidth

    val captureHeight: Int
        get() = currentCaptureHeight

    /**
     * Starts a persistent capture session using an already-authorized [projection].
     * Caller MUST have already started the mediaProjection foreground service.
     */
    fun start(
        projection: MediaProjection,
        maxSidePx: Int = CaptureMath.DEFAULT_MAX_SIDE_PX,
    ) {
        synchronized(stateLock) {
            releaseInternal(stopProjection = true)

            val displayInfo = readDisplaySnapshot(context)
            val (targetW, targetH) = CaptureMath.computeScaledCaptureSize(
                physWidth = displayInfo.physWidth,
                physHeight = displayInfo.physHeight,
                maxSidePx = maxSidePx,
            )

            val thread = HandlerThread("SimCityCaptureCallback").apply { start() }
            val handler = Handler(thread.looper)

            val callback = object : MediaProjection.Callback() {
                override fun onStop() {
                    synchronized(stateLock) {
                        releaseInternal(stopProjection = false)
                    }
                    onProjectionStopped()
                }
            }

            // Red line #2 (SPEC 3.2): MUST registerCallback BEFORE createVirtualDisplay.
            projection.registerCallback(callback, handler)

            // Red line #4 (SPEC 3.2): RGBA_8888, maxImages = 2, no high-frequency listener.
            val reader = ImageReader.newInstance(
                targetW,
                targetH,
                PixelFormat.RGBA_8888,
                MAX_IMAGES,
            )

            val vDisplay = try {
                projection.createVirtualDisplay(
                    VIRTUAL_DISPLAY_NAME,
                    targetW,
                    targetH,
                    displayInfo.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    reader.surface,
                    null,
                    handler,
                )
            } catch (t: Throwable) {
                reader.close()
                runCatching { projection.unregisterCallback(callback) }
                thread.quitSafely()
                throw t
            }

            callbackThread = thread
            callbackHandler = handler
            mediaProjection = projection
            projectionCallback = callback
            imageReader = reader
            virtualDisplay = vDisplay
            currentCaptureWidth = targetW
            currentCaptureHeight = targetH
            active = true
        }
    }

    /**
     * Captures a single frame on demand and encodes it to WebP on Dispatchers.IO.
     * Reuses the existing VirtualDisplay, resizing in place if orientation or maxSidePx changed.
     */
    suspend fun captureWebP(
        options: CaptureOptions = CaptureOptions(),
        maxAcquireAttempts: Int = DEFAULT_ACQUIRE_ATTEMPTS,
        retryDelayMs: Long = DEFAULT_RETRY_DELAY_MS,
    ): CapturedFrame? = withContext(Dispatchers.IO) {
        captureMutex.withLock {
            if (!active) return@withLock null

            val displayInfo = readDisplaySnapshot(context)
            val (desiredW, desiredH) = CaptureMath.computeScaledCaptureSize(
                physWidth = displayInfo.physWidth,
                physHeight = displayInfo.physHeight,
                maxSidePx = options.maxSidePx,
            )

            val resized = ensureVirtualDisplaySize(desiredW, desiredH, displayInfo.densityDpi)
            if (resized) {
                // Allow SurfaceFlinger to render at least one frame onto the resized surface.
                delay(RESIZE_SETTLE_DELAY_MS)
            }

            var image: Image? = null
            for (attempt in 0 until maxAcquireAttempts) {
                val reader = synchronized(stateLock) {
                    if (!active) return@withLock null
                    imageReader
                } ?: return@withLock null

                image = reader.acquireLatestImage()
                if (image != null) break
                if (attempt + 1 < maxAcquireAttempts) {
                    delay(retryDelayMs)
                }
            }

            val acquiredImage = image ?: return@withLock null
            encodeImageToWebP(
                image = acquiredImage,
                options = options,
                displayInfo = displayInfo,
            )
        }
    }

    fun stop() {
        synchronized(stateLock) {
            releaseInternal(stopProjection = true)
        }
    }

    private fun ensureVirtualDisplaySize(
        desiredWidth: Int,
        desiredHeight: Int,
        densityDpi: Int,
    ): Boolean {
        synchronized(stateLock) {
            if (!active) return false
            if (desiredWidth == currentCaptureWidth && desiredHeight == currentCaptureHeight) {
                return false
            }
            val vDisplay = virtualDisplay ?: return false
            val oldReader = imageReader

            val newReader = ImageReader.newInstance(
                desiredWidth,
                desiredHeight,
                PixelFormat.RGBA_8888,
                MAX_IMAGES,
            )
            // Resize existing VirtualDisplay without calling createVirtualDisplay() again (Android 14+).
            vDisplay.resize(desiredWidth, desiredHeight, densityDpi)
            vDisplay.setSurface(newReader.surface)
            imageReader = newReader
            currentCaptureWidth = desiredWidth
            currentCaptureHeight = desiredHeight
            oldReader?.close()
            return true
        }
    }

    private fun encodeImageToWebP(
        image: Image,
        options: CaptureOptions,
        displayInfo: DisplaySnapshot,
    ): CapturedFrame {
        var paddedBitmap: Bitmap? = null
        var unpaddedBitmap: Bitmap? = null
        var roiBitmap: Bitmap? = null
        try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val width = image.width
            val height = image.height

            val paddedWidth = CaptureMath.computePaddedWidth(width, pixelStride, rowStride)
            paddedBitmap = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
            paddedBitmap.copyPixelsFromBuffer(buffer)

            val fullFrameBitmap = if (paddedWidth > width) {
                unpaddedBitmap = Bitmap.createBitmap(paddedBitmap, 0, 0, width, height)
                unpaddedBitmap
            } else {
                paddedBitmap
            }

            val outputBitmap = applyOptionalRoi(fullFrameBitmap, options.roi)?.also {
                roiBitmap = it
            } ?: fullFrameBitmap

            val stream = ByteArrayOutputStream()
            val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                @Suppress("DEPRECATION")
                Bitmap.CompressFormat.WEBP
            }
            val compressed = outputBitmap.compress(format, options.webpQuality, stream)
            check(compressed) { "Bitmap.compress(WEBP) returned false" }

            return CapturedFrame(
                webpBytes = stream.toByteArray(),
                captureWidth = outputBitmap.width,
                captureHeight = outputBitmap.height,
                physWidth = displayInfo.physWidth,
                physHeight = displayInfo.physHeight,
                rotationDegrees = displayInfo.rotationDegrees,
                capturedAtMs = System.currentTimeMillis(),
            )
        } finally {
            // Red line #4 (SPEC 3.2): image.close() MUST always run in finally.
            image.close()
            roiBitmap?.recycle()
            unpaddedBitmap?.recycle()
            paddedBitmap?.recycle()
        }
    }

    private fun applyOptionalRoi(bitmap: Bitmap, roi: List<Float>?): Bitmap? {
        if (roi == null || roi.size != 4) return null
        val left = (roi[0] * bitmap.width).roundToInt().coerceIn(0, bitmap.width - 1)
        val top = (roi[1] * bitmap.height).roundToInt().coerceIn(0, bitmap.height - 1)
        val right = (roi[2] * bitmap.width).roundToInt().coerceIn(left + 1, bitmap.width)
        val bottom = (roi[3] * bitmap.height).roundToInt().coerceIn(top + 1, bitmap.height)
        val cropW = min(right - left, bitmap.width - left)
        val cropH = min(bottom - top, bitmap.height - top)
        if (cropW <= 0 || cropH <= 0) return null
        return Bitmap.createBitmap(bitmap, left, top, cropW, cropH)
    }

    private fun releaseInternal(stopProjection: Boolean) {
        active = false
        currentCaptureWidth = 0
        currentCaptureHeight = 0

        virtualDisplay?.release()
        virtualDisplay = null

        imageReader?.close()
        imageReader = null

        val proj = mediaProjection
        val cb = projectionCallback
        mediaProjection = null
        projectionCallback = null

        if (proj != null) {
            if (cb != null) {
                runCatching { proj.unregisterCallback(cb) }
            }
            if (stopProjection) {
                runCatching { proj.stop() }
            }
        }

        callbackThread?.quitSafely()
        callbackThread = null
        callbackHandler = null
    }

    companion object {
        private const val VIRTUAL_DISPLAY_NAME = "SimCityAgentVirtualDisplay"
        private const val MAX_IMAGES = 2
        private const val DEFAULT_ACQUIRE_ATTEMPTS = 8
        private const val DEFAULT_RETRY_DELAY_MS = 60L
        private const val RESIZE_SETTLE_DELAY_MS = 80L

        fun readDisplaySnapshot(context: Context): DisplaySnapshot {
            val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val (physW, physH) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = windowManager.currentWindowMetrics.bounds
                bounds.width() to bounds.height()
            } else {
                val metrics = DisplayMetrics()
                @Suppress("DEPRECATION")
                windowManager.defaultDisplay.getRealMetrics(metrics)
                metrics.widthPixels to metrics.heightPixels
            }

            val displayManager =
                context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            val rotationConst = displayManager.getDisplay(Display.DEFAULT_DISPLAY)?.rotation
                ?: Surface.ROTATION_0
            val rotationDegrees = when (rotationConst) {
                Surface.ROTATION_90 -> 90
                Surface.ROTATION_180 -> 180
                Surface.ROTATION_270 -> 270
                else -> 0
            }

            val densityDpi = context.resources.displayMetrics.densityDpi.coerceAtLeast(160)
            return DisplaySnapshot(
                physWidth = physW.coerceAtLeast(1),
                physHeight = physH.coerceAtLeast(1),
                densityDpi = densityDpi,
                rotationDegrees = rotationDegrees,
            )
        }

        /**
         * Persists a captured WebP frame to app-specific storage on Dispatchers.IO for local verification.
         */
        suspend fun saveFrameToDisk(
            context: Context,
            frame: CapturedFrame,
            filePrefix: String = "selftest",
        ): File = withContext(Dispatchers.IO) {
            val baseDir = context.getExternalFilesDir("captures")
                ?: File(context.filesDir, "captures")
            if (!baseDir.exists()) {
                baseDir.mkdirs()
            }
            val outFile = File(baseDir, "${filePrefix}_${frame.capturedAtMs}.webp")
            outFile.writeBytes(frame.webpBytes)
            outFile
        }
    }
}
