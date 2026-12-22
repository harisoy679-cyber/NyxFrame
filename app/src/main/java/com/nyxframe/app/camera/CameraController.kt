package com.nyxframe.app.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.media.ImageReader
import android.util.Range
import android.util.Size
import android.view.Surface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class CameraController(context: Context) {
    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var cameraId: String = manager.cameraIdList.firstOrNull { id ->
        manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
    } ?: manager.cameraIdList.first()

    fun maxExposureSeconds(): Double {
        val range = manager.getCameraCharacteristics(cameraId).get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        return (range?.upper ?: 2_000_000_000L) / 1_000_000_000.0
    }

    @SuppressLint("MissingPermission")
    fun open(texture: SurfaceTexture, onReady: (Boolean) -> Unit) {
        try {
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) { device = camera; onReady(true) }
                override fun onDisconnected(camera: CameraDevice) { camera.close(); device = null; onReady(false) }
                override fun onError(camera: CameraDevice, error: Int) { camera.close(); device = null; onReady(false) }
            }, null)
        } catch (_: Exception) { onReady(false) }
    }

    fun startPreview(texture: SurfaceTexture) {
        val camera = device ?: return
        try {
            texture.setDefaultBufferSize(1280, 720)
            val previewSurface = Surface(texture)
            val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(previewSurface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }
            camera.createCaptureSession(listOf(previewSurface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(configured: CameraCaptureSession) {
                    session?.close()
                    session = configured
                    try { configured.setRepeatingRequest(request.build(), null, null) } catch (_: Exception) {}
                }
                override fun onConfigureFailed(failed: CameraCaptureSession) {}
            }, null)
        } catch (_: Exception) {}
    }

    fun captureBurst(exposureNs: Long, iso: Int, focusDiopters: Float, frames: Int): List<Bitmap> {
        val camera = device ?: return emptyList()
        if (frames < 1 || exposureNs < 1 || iso < 1) return emptyList()
        val output = java.util.Collections.synchronizedList(mutableListOf<Bitmap>())
        val latch = CountDownLatch(frames)
        val received = AtomicInteger(0)
        val imageReader = ImageReader.newInstance(1280, 720, ImageFormat.JPEG, (frames.coerceAtMost(8) + 2))
        reader?.close()
        reader = imageReader
        imageReader.setOnImageAvailableListener({ source ->
            while (true) {
                val image = try { source.acquireNextImage() } catch (_: Exception) { null } ?: break
                try {
                    val buffer = image.planes[0].buffer
                    val bytes = ByteArray(buffer.remaining())
                    buffer.get(bytes)
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let {
                        output.add(it)
                        received.incrementAndGet()
                        latch.countDown()
                    }
                } finally { image.close() }
            }
        }, null)

        val done = CountDownLatch(1)
        try {
            val previewSurface = Surface(android.graphics.SurfaceTexture(false).apply { setDefaultBufferSize(1280, 720) })
            camera.createCaptureSession(listOf(imageReader.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(captureSession: CameraCaptureSession) {
                    session?.close()
                    session = captureSession
                    try {
                        val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                            addTarget(imageReader.surface)
                            set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_OFF)
                            set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                            set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                            set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
                            set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
                            val chars = manager.getCameraCharacteristics(cameraId)
                            val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
                            val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
                            set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposureNs.coerceIn(expRange?.lower ?: 1L, expRange?.upper ?: exposureNs))
                            set(CaptureRequest.SENSOR_SENSITIVITY, isoRange?.let { iso.coerceIn(it.lower, it.upper) } ?: iso)
                            val minFocus = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                            set(CaptureRequest.LENS_FOCUS_DISTANCE, focusDiopters.coerceIn(0f, minFocus))
                        }
                        val requests = List(frames) { request.build() }
                        captureSession.captureBurst(requests, object : CameraCaptureSession.CaptureCallback() {
                            override fun onCaptureSequenceCompleted(s: CameraCaptureSession, sequenceId: Int, frameNumber: Long) { done.countDown() }
                            override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, failure: CaptureFailure) { done.countDown() }
                        }, null)
                    } catch (_: Exception) { done.countDown() }
                }
                override fun onConfigureFailed(captureSession: CameraCaptureSession) { done.countDown() }
            }, null)
            done.await(90, TimeUnit.SECONDS)
            latch.await(10, TimeUnit.SECONDS)
        } catch (_: Exception) {
        } finally {
            imageReader.close()
            if (reader === imageReader) reader = null
        }
        return output.toList()
    }

    fun close() {
        try { session?.close() } catch (_: Exception) {}
        try { device?.close() } catch (_: Exception) {}
        try { reader?.close() } catch (_: Exception) {}
        session = null
        device = null
        reader = null
    }
}
