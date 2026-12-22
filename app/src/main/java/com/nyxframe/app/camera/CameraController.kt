package com.nyxframe.app.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class CameraController(context: Context) {
    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val cameraId: String = manager.cameraIdList.firstOrNull { id ->
        manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
    } ?: manager.cameraIdList.first()

    private val thread = HandlerThread("NyxFrameCamera").apply { start() }
    private val handler = Handler(thread.looper)
    @Volatile private var device: CameraDevice? = null
    @Volatile private var session: CameraCaptureSession? = null
    @Volatile private var reader: ImageReader? = null
    @Volatile private var previewSurface: Surface? = null
    @Volatile private var previewTexture: SurfaceTexture? = null
    @Volatile private var closed = false

    fun maxExposureSeconds(): Double {
        val range = manager.getCameraCharacteristics(cameraId).get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        return (range?.upper ?: 2_000_000_000L) / 1_000_000_000.0
    }

    @SuppressLint("MissingPermission")
    fun open(texture: SurfaceTexture, onReady: (Boolean) -> Unit) {
        if (closed) return onReady(false)
        try {
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    device = camera
                    onReady(true)
                }
                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (device === camera) device = null
                    onReady(false)
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (device === camera) device = null
                    onReady(false)
                }
            }, handler)
        } catch (_: Exception) {
            onReady(false)
        }
    }

    fun startPreview(texture: SurfaceTexture, onReady: (Boolean) -> Unit) {
        val camera = device ?: return onReady(false)
        try {
            val chars = manager.getCameraCharacteristics(cameraId)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val jpegSizes = map?.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()
            val jpegSize = jpegSizes.firstOrNull { it.width == 1280 && it.height == 720 }
                ?: jpegSizes.minByOrNull { kotlin.math.abs(it.width * it.height - 1280 * 720) }
                ?: Size(1280, 720)
            texture.setDefaultBufferSize(1280, 720)
            val surface = Surface(texture)
            val imageReader = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 4)
            reader?.close()
            reader = imageReader
            previewSurface?.release()
            previewSurface = surface
            previewTexture = texture

            val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }
            camera.createCaptureSession(listOf(surface, imageReader.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(configured: CameraCaptureSession) {
                    if (closed) {
                        configured.close()
                        return onReady(false)
                    }
                    session?.close()
                    session = configured
                    try {
                        configured.setRepeatingRequest(request.build(), null, handler)
                        onReady(true)
                    } catch (_: Exception) {
                        onReady(false)
                    }
                }
                override fun onConfigureFailed(failed: CameraCaptureSession) { onReady(false) }
            }, handler)
        } catch (_: Exception) {
            onReady(false)
        }
    }

    fun captureBurst(
        exposureNs: Long,
        iso: Int,
        focusDiopters: Float,
        frames: Int,
        onProgress: (Int) -> Unit
    ): Int {
        val camera = device ?: return 0
        val activeSession = session ?: return 0
        val imageReader = reader ?: return 0
        if (frames !in 1..15 || exposureNs < 1L || iso < 1) return 0

        val bitmaps = Collections.synchronizedList(mutableListOf<Bitmap>())
        val imageLatch = CountDownLatch(frames)
        val captureLatch = CountDownLatch(frames)
        val received = AtomicInteger(0)

        try {
            while (true) {
                val stale = imageReader.acquireNextImage() ?: break
                stale.close()
            }
        } catch (_: Exception) {}

        imageReader.setOnImageAvailableListener({ source ->
            while (true) {
                val image = try { source.acquireNextImage() } catch (_: Exception) { null } ?: break
                try {
                    val buffer = image.planes[0].buffer
                    val bytes = ByteArray(buffer.remaining())
                    buffer.get(bytes)
                    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    if (bitmap != null && received.get() < frames) {
                        bitmaps.add(bitmap)
                        val count = received.incrementAndGet()
                        onProgress(count)
                    }
                } finally {
                    image.close()
                    imageLatch.countDown()
                }
            }
        }, handler)

        try {
            val chars = manager.getCameraCharacteristics(cameraId)
            val exposureRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            val sensitivityRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            val minFocus = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
            val safeExposure = exposureNs.coerceIn(exposureRange?.lower ?: 1L, exposureRange?.upper ?: exposureNs)
            val safeIso = sensitivityRange?.let { iso.coerceIn(it.lower, it.upper) } ?: iso
            val safeFocus = focusDiopters.coerceIn(0f, minFocus)

            val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(imageReader.surface)
                set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_OFF)
                set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
                set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
                set(CaptureRequest.SENSOR_EXPOSURE_TIME, safeExposure)
                set(CaptureRequest.SENSOR_SENSITIVITY, safeIso)
                set(CaptureRequest.LENS_FOCUS_DISTANCE, safeFocus)
            }
            activeSession.captureBurst(List(frames) { request.build() }, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                    captureLatch.countDown()
                }
                override fun onCaptureFailed(s: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
                    captureLatch.countDown()
                }
            }, handler)

            val timeoutSeconds = ((safeExposure / 1_000_000_000.0) * frames + 30.0).toLong().coerceAtLeast(30L)
            captureLatch.await(timeoutSeconds, TimeUnit.SECONDS)
            imageLatch.await(15, TimeUnit.SECONDS)
        } catch (_: Exception) {
        } finally {
            imageReader.setOnImageAvailableListener(null, null)
            synchronized(bitmaps) { bitmaps.forEach { it.recycle() } }
        }
        return received.get()
    }

    fun close() {
        closed = true
        try { session?.close() } catch (_: Exception) {}
        try { device?.close() } catch (_: Exception) {}
        try { reader?.close() } catch (_: Exception) {}
        try { previewSurface?.release() } catch (_: Exception) {}
        session = null
        device = null
        reader = null
        previewSurface = null
        try { thread.quitSafely() } catch (_: Exception) {}
    }
}
