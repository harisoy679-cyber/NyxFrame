package com.nyxframe.app.camera

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.media.ImageReader
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Size
import android.view.Surface
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class CameraController(private val context: Context) {
    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val cameraId: String = manager.cameraIdList.firstOrNull { id ->
        manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
    } ?: manager.cameraIdList.first()
    private val characteristics = manager.getCameraCharacteristics(cameraId)
    private val manualSensor = CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in
        (characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf())
    private val thread = HandlerThread("NyxFrameCamera").apply { start() }
    private val handler = Handler(thread.looper)

    @Volatile private var device: CameraDevice? = null
    @Volatile private var session: CameraCaptureSession? = null
    @Volatile private var reader: ImageReader? = null
    @Volatile private var previewSurface: Surface? = null
    @Volatile private var closed = false

    fun maxExposureSeconds(): Double {
        val range = characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        return (range?.upper ?: 2_000_000_000L) / 1_000_000_000.0
    }

    fun minIso(): Int = characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.lower ?: 100
    fun maxIso(): Int = characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.upper ?: 800
    fun minimumFocusDistance(): Float = characteristics.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
    fun supportsManualSensor(): Boolean = manualSensor

    @SuppressLint("MissingPermission")
    fun open(texture: SurfaceTexture, onReady: (Boolean) -> Unit) {
        if (closed) return onReady(false)
        try {
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (closed) {
                        camera.close()
                        onReady(false)
                    } else {
                        device = camera
                        onReady(true)
                    }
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
        if (closed) return onReady(false)
        try {
            val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val jpegSizes = map?.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()
            if (jpegSizes.isEmpty()) return onReady(false)
            val jpegSize = jpegSizes.firstOrNull { it.width == 1280 && it.height == 720 }
                ?: jpegSizes.minByOrNull { kotlin.math.abs(it.width * it.height - 1280 * 720) }!!
            val previewSizes = map?.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
            val previewSize = previewSizes.filter { it.width <= 1920 && it.width * 3 == it.height * 4 }
                .maxByOrNull { it.width } ?: Size(640, 480)

            texture.setDefaultBufferSize(previewSize.width, previewSize.height)
            val surface = Surface(texture)
            val imageReader = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 3)
            reader?.close()
            reader = imageReader
            previewSurface?.release()
            previewSurface = surface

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
                    try {
                        session?.close()
                        session = configured
                        configured.setRepeatingRequest(request.build(), null, handler)
                        onReady(true)
                    } catch (_: Exception) {
                        onReady(false)
                    }
                }
                override fun onConfigureFailed(failed: CameraCaptureSession) = onReady(false)
            }, handler)
        } catch (_: Exception) {
            onReady(false)
        }
    }

    /**
     * Captures a short burst, averages the received JPEG frames, and saves one result.
     * This is a basic mean stack; it does not perform star alignment or sigma clipping.
     */
    fun captureBurst(
        exposureNs: Long,
        iso: Int,
        focusDiopters: Float,
        frames: Int,
        onProgress: (Int) -> Unit
    ): String {
        val camera = device ?: return "Kamera belum siap"
        val activeSession = session ?: return "Sesi kamera belum siap"
        val imageReader = reader ?: return "ImageReader belum siap"
        if (frames !in 1..15 || exposureNs < 1L || iso < 1) return "Pengaturan capture tidak valid"

        val imageLatch = CountDownLatch(frames)
        val captureLatch = CountDownLatch(frames)
        val received = AtomicInteger(0)
        var accumulator: LongArray? = null
        var outputWidth = 0
        var outputHeight = 0

        try {
            imageReader.setOnImageAvailableListener({ source ->
                while (true) {
                    val image = try { source.acquireNextImage() } catch (_: Exception) { null } ?: break
                    try {
                        val buffer = image.planes[0].buffer
                        val bytes = ByteArray(buffer.remaining())
                        buffer.get(bytes)
                        var bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        if (bitmap != null) {
                            val maxDimension = 1600
                            if (bitmap.width > maxDimension || bitmap.height > maxDimension) {
                                val scale = minOf(maxDimension.toFloat() / bitmap.width, maxDimension.toFloat() / bitmap.height)
                                val scaled = Bitmap.createScaledBitmap(
                                    bitmap,
                                    (bitmap.width * scale).toInt().coerceAtLeast(1),
                                    (bitmap.height * scale).toInt().coerceAtLeast(1),
                                    true
                                )
                                if (scaled !== bitmap) bitmap.recycle()
                                bitmap = scaled
                            }
                            if (accumulator == null) {
                                outputWidth = bitmap.width
                                outputHeight = bitmap.height
                                accumulator = LongArray(outputWidth * outputHeight * 3)
                            }
                            if (bitmap.width == outputWidth && bitmap.height == outputHeight) {
                                val pixels = IntArray(outputWidth)
                                val sums = accumulator!!
                                for (y in 0 until outputHeight) {
                                    bitmap.getPixels(pixels, 0, outputWidth, 0, y, outputWidth, 1)
                                    for (x in 0 until outputWidth) {
                                        val pixel = pixels[x]
                                        val index = (y * outputWidth + x) * 3
                                        sums[index] += Color.red(pixel).toLong()
                                        sums[index + 1] += Color.green(pixel).toLong()
                                        sums[index + 2] += Color.blue(pixel).toLong()
                                    }
                                }
                                val count = received.incrementAndGet()
                                onProgress(count)
                            }
                            bitmap.recycle()
                        }
                    } catch (_: Exception) {
                        // A damaged frame is skipped; other frames can still be saved.
                    } finally {
                        image.close()
                        imageLatch.countDown()
                    }
                }
            }, handler)

            while (true) {
                val stale = try { imageReader.acquireNextImage() } catch (_: Exception) { null } ?: break
                stale.close()
            }

            val exposureRange = characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            val sensitivityRange = characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            val minFocus = minimumFocusDistance()
            val safeExposure = exposureRange?.let { exposureNs.coerceIn(it.lower, it.upper) } ?: exposureNs
            val safeIso = sensitivityRange?.let { iso.coerceIn(it.lower, it.upper) } ?: iso
            val safeFocus = focusDiopters.coerceIn(0f, minFocus)

            val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(imageReader.surface)
                if (manualSensor) {
                    set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_OFF)
                    set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                    set(CaptureRequest.SENSOR_EXPOSURE_TIME, safeExposure)
                    set(CaptureRequest.SENSOR_SENSITIVITY, safeIso)
                } else {
                    set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
                }
                if (minFocus > 0f) {
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                    set(CaptureRequest.LENS_FOCUS_DISTANCE, safeFocus)
                } else {
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                }
            }.build()

            activeSession.captureBurst(List(frames) { request }, object : CameraCaptureSession.CaptureCallback() {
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
        } catch (e: Exception) {
            return "Capture gagal: ${e.message ?: "kesalahan kamera"}"
        } finally {
            try { imageReader.setOnImageAvailableListener(null, null) } catch (_: Exception) {}
            restorePreview(camera, activeSession)
        }

        val sums = accumulator ?: return "Gagal: tidak ada frame JPEG yang dapat dibaca"
        val count = received.get()
        if (count == 0 || outputWidth <= 0 || outputHeight <= 0) return "Gagal: frame kosong"
        return try {
            saveMeanStack(sums, outputWidth, outputHeight, count)
        } catch (e: Exception) {
            "Gagal menyimpan hasil: ${e.message ?: "penyimpanan tidak tersedia"}"
        }
    }

    private fun restorePreview(camera: CameraDevice, activeSession: CameraCaptureSession) {
        if (closed) return
        try {
            val surface = previewSurface ?: return
            val previewRequest = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surface)
                set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }.build()
            activeSession.setRepeatingRequest(previewRequest, null, handler)
        } catch (_: Exception) {
            // The session may have been closed by Android while the activity was backgrounded.
        }
    }

    private fun saveMeanStack(sums: LongArray, width: Int, height: Int, count: Int): String {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val row = IntArray(width)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val i = (y * width + x) * 3
                row[x] = Color.rgb(
                    (sums[i] / count).toInt().coerceIn(0, 255),
                    (sums[i + 1] / count).toInt().coerceIn(0, 255),
                    (sums[i + 2] / count).toInt().coerceIn(0, 255)
                )
            }
            bitmap.setPixels(row, 0, width, 0, y, width, 1)
        }

        val name = "NyxFrame_${System.currentTimeMillis()}.jpg"
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/NyxFrame")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("MediaStore menolak penyimpanan")
                try {
                    context.contentResolver.openOutputStream(uri)?.use { stream ->
                        if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 95, stream)) {
                            throw IllegalStateException("JPEG gagal ditulis")
                        }
                    } ?: throw IllegalStateException("Output stream tidak tersedia")
                    val ready = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                    context.contentResolver.update(uri, ready, null, null)
                } catch (e: Exception) {
                    context.contentResolver.delete(uri, null, null)
                    throw e
                }
            } else {
                val directory = context.getExternalFilesDir(Environment.DIRECTORY_PICTURES)
                    ?: throw IllegalStateException("Folder Pictures tidak tersedia")
                if (!directory.exists()) directory.mkdirs()
                File(directory, name).outputStream().use { stream ->
                    if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 95, stream)) {
                        throw IllegalStateException("JPEG gagal ditulis")
                    }
                }
            }
        } finally {
            bitmap.recycle()
        }
        return "Tersimpan di Pictures/NyxFrame: $name • $count frame (mean stack)"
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
