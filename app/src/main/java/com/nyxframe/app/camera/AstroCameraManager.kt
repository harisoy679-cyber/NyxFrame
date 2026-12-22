package com.nyxframe.app.camera

import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CameraCharacteristics
import android.util.Range
import kotlin.math.ceil

class AstroCameraManager(private val context: Context) {

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var cameraId: String = "0"

    data class CameraCapabilities(
        val maxExposureTimeNs: Long,
        val maxExposureTimeSec: Double,
        val isoRange: Range<Int>,
        val minFocusDistance: Float,
        val hasRawSupport: Boolean
    )

    /** Reads the real limits reported by the selected camera. */
    fun getCapabilities(cameraManager: CameraManager): CameraCapabilities {
        val characteristics = cameraManager.getCameraCharacteristics(cameraId)
        val exposureRange = characteristics.get(
            CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE
        ) ?: throw IllegalStateException("Exposure range not supported")

        val isoRange = characteristics.get(
            CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE
        ) ?: Range(100, 800)

        val minFocusDistance = characteristics.get(
            CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE
        ) ?: 0f

        val availableCapabilities = characteristics.get(
            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES
        )
        val hasRaw = availableCapabilities?.contains(
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW
        ) ?: false

        return CameraCapabilities(
            maxExposureTimeNs = exposureRange.upper,
            maxExposureTimeSec = exposureRange.upper / 1_000_000_000.0,
            isoRange = isoRange,
            minFocusDistance = minFocusDistance,
            hasRawSupport = hasRaw
        )
    }

    /**
     * Estimates the number of subframes needed for a target integration time.
     * This is computational integration, not one continuous sensor exposure.
     */
    fun calculateRequiredFrames(
        targetExposureSec: Double,
        maxHardwareExposureSec: Double
    ): Int {
        require(targetExposureSec > 0.0) { "Target exposure must be greater than zero" }
        require(maxHardwareExposureSec > 0.0) {
            "Maximum hardware exposure must be greater than zero"
        }
        if (targetExposureSec <= maxHardwareExposureSec) return 1
        return ceil(targetExposureSec / maxHardwareExposureSec).toInt()
    }

    /** Builds a manual Camera2 request for astrophotography capture. */
    fun buildAstroCaptureRequest(
        device: CameraDevice,
        exposureTimeNs: Long,
        iso: Int,
        focusDistance: Float = 0f
    ): CaptureRequest.Builder {
        require(exposureTimeNs > 0L) { "Exposure time must be greater than zero" }
        require(iso > 0) { "ISO must be greater than zero" }
        require(focusDistance >= 0f) { "Focus distance cannot be negative" }

        val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_MANUAL)

        builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_OFF)
        builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
        builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
        builder.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF)

        builder.set(
            CaptureRequest.NOISE_REDUCTION_MODE,
            CameraMetadata.NOISE_REDUCTION_MODE_OFF
        )
        builder.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
        builder.set(
            CaptureRequest.COLOR_CORRECTION_MODE,
            CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX
        )
        builder.set(
            CaptureRequest.TONEMAP_MODE,
            CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE
        )
        builder.set(CaptureRequest.SHADING_MODE, CameraMetadata.SHADING_MODE_OFF)

        builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposureTimeNs)
        builder.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
        builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, focusDistance)
        builder.set(
            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
            CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF
        )

        return builder
    }

    /** Opens the selected camera. CAMERA permission must already be granted. */
    fun openCamera(
        cameraManager: CameraManager,
        stateCallback: CameraDevice.StateCallback
    ) {
        cameraManager.openCamera(cameraId, stateCallback, null)
    }

    /** Allows callers to select a camera ID obtained from CameraManager. */
    fun selectCamera(id: String) {
        require(id.isNotBlank()) { "Camera ID cannot be blank" }
        cameraId = id
    }

    fun close() {
        captureSession?.close()
        captureSession = null
        cameraDevice?.close()
        cameraDevice = null
    }
}