package com.nyxframe.app.camera

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.*
import android.hardware.camera2.*
import android.media.*
import android.os.*
import android.provider.MediaStore
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import android.util.Size
import android.view.Surface
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.ceil

@SuppressLint("MissingPermission")
class CameraController(private val context: Context, lens: Int = 0) {
    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    // Urutkan kamera belakang berdasarkan resolusi RAW tertinggi agar lensa utama
    // beresolusi terbesar menjadi pilihan pertama (default).
    private fun maxOutputArea(cameraId: String): Long {
        val characteristics = manager.getCameraCharacteristics(cameraId)
        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: return 0L
        val rawSizes = (map.getOutputSizes(ImageFormat.RAW_SENSOR)?.toList() ?: emptyList()) +
            (map.getHighResolutionOutputSizes(ImageFormat.RAW_SENSOR)?.toList() ?: emptyList())
        val sizes = if (rawSizes.isNotEmpty()) rawSizes else
            (map.getOutputSizes(ImageFormat.JPEG) ?: emptyArray()).toList()
        return sizes.maxOfOrNull { it.width.toLong() * it.height.toLong() } ?: 0L
    }

    private val ids = manager.cameraIdList.filter {
        manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
    }.ifEmpty { manager.cameraIdList.toList() }
        .sortedByDescending { maxOutputArea(it) }
    init { require(ids.isNotEmpty()) { "Perangkat tidak memiliki kamera yang dapat digunakan" } }
    val lenses = ids.size
    private val id = ids[Math.floorMod(lens, ids.size)]
    var kelvin = 5500
    @Volatile var thumbnail: Bitmap? = null
    // Penyimpanan di latar belakang: maksimal 2 foto menunggu agar memori aman.
    @Volatile var onSaved: ((String) -> Unit)? = null
    private val saver = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val slots = java.util.concurrent.Semaphore(2)
    @Volatile var lastSavedUri: Uri? = null
    private var transform: android.hardware.camera2.params.ColorSpaceTransform? = null
    var align = true
    val force = true
    private var stars = listOf<Pair<Int, Int>>()
    private var dx = 0
    private var dy = 0
    // Rotasi relatif bidang bintang terhadap frame referensi (radian).
    private var starRotation = 0.0
    private val chars = manager.getCameraCharacteristics(id)
    private val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
    private val postProcessing = CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING in caps
    private val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!

    val manual = CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in caps
    private val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
    private val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
    val maxExposure = (expRange?.upper ?: 100_000_000L) / 1e9
    val minIso = isoRange?.lower ?: 100
    val maxIso = isoRange?.upper ?: 800
    val minFocus = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
    // false berarti Kelvin hanya dipetakan ke preset terdekat.
    val exactKelvin get() = postProcessing && chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1) != null
    val raw = CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW in caps &&
        (map.getOutputSizes(ImageFormat.RAW_SENSOR)?.isNotEmpty() == true ||
            map.getHighResolutionOutputSizes(ImageFormat.RAW_SENSOR)?.isNotEmpty() == true)

    private val thread = HandlerThread("cam").apply { start() }
    private val handler = Handler(thread.looper)
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var preview: Surface? = null
    @Volatile private var closed = false
    private val images = LinkedBlockingQueue<Image>()

    private var rejected = Double.MAX_VALUE

    fun frames(seconds: Double) = if (manual) ceil(seconds / maxExposure - 1e-6).toInt().coerceIn(1, 600) else 16

    private var jpegReader: ImageReader? = null
    private val jpegs = LinkedBlockingQueue<Image>()

    fun open(texture: SurfaceTexture, onState: (String) -> Unit) {
        check(!closed) { "CameraController sudah ditutup; buat controller baru" }
        val format = if (raw) ImageFormat.RAW_SENSOR else ImageFormat.JPEG
        // Gunakan ukuran sensor RAW terbesar yang benar-benar dilaporkan perangkat.
        // Gabungkan regular dan high-resolution outputs, lalu hilangkan duplikasi.
        val sizes = ((map.getOutputSizes(format) ?: emptyArray()).toList() +
            (map.getHighResolutionOutputSizes(format) ?: emptyArray()).toList())
            .distinctBy { it.width to it.height }
        // Perkiraan byte per piksel saat stacking: RAW 8, JPEG 20. Sisakan ruang untuk aplikasi.
        val limit = Runtime.getRuntime().maxMemory() * 6 / 10 / (if (raw) 8 else 20)
        val fitting = sizes.filter { it.width.toLong() * it.height <= limit }.ifEmpty { sizes }
        val size = fitting.maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: throw IllegalStateException("Ukuran output kamera tidak tersedia untuk format $format")
        val view = map.getOutputSizes(SurfaceTexture::class.java)
            .filter { it.width <= 1920 && it.width * 3 == it.height * 4 }
            .maxByOrNull { it.width } ?: Size(640, 480)
        texture.setDefaultBufferSize(view.width, view.height)
        preview = Surface(texture)
        val standard = (map.getOutputSizes(format) ?: emptyArray()).filter { it.width.toLong() * it.height <= limit }
            .maxByOrNull { it.width.toLong() * it.height }
        var current: Size = size
        fun createReader(target: Size) = ImageReader.newInstance(target.width, target.height, format, 4).apply {
            setOnImageAvailableListener({ r ->
                if (closed) {
                    try { r.acquireNextImage()?.close() } catch (_: Exception) {}
                } else {
                    try {
                        val image = r.acquireNextImage()
                        if (image != null && !images.offer(image)) image.close()
                    } catch (_: IllegalStateException) {}
                }
            }, handler)
        }
        reader = createReader(size)
        manager.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (closed) {
                    camera.close()
                    return
                }
                device = camera
                fun configure() {
                    @Suppress("DEPRECATION")
                    camera.createCaptureSession(listOfNotNull(preview, reader?.surface, jpegReader?.surface), object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        if (closed || device !== camera) {
                            s.close()
                            return
                        }
                        session = s
                        Handler(Looper.getMainLooper()).post { onState("Siap") }
                    }
                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        // Bila tiga output tidak didukung, ulangi tanpa output burst.
                        if (jpegReader != null) {
                            jpegReader?.close()
                            jpegReader = null
                            configure()
                        } else if (standard != null && standard != current) {
                            // Resolusi tinggi ditolak sesi: turun ke resolusi standar.
                            reader?.close()
                            current = standard
                            reader = createReader(standard)
                            configure()
                        } else Handler(Looper.getMainLooper()).post { onState("Konfigurasi kamera gagal") }
                    }
                }, handler)
                }
                configure()
            }
            override fun onDisconnected(camera: CameraDevice) {
                if (device === camera) {
                    session?.close()
                    session = null
                    device = null
                }
                camera.close()
                Handler(Looper.getMainLooper()).post {
                    if (!closed) onState("Kamera terputus")
                }
            }
            override fun onError(camera: CameraDevice, error: Int) {
                if (device === camera) {
                    session?.close()
                    session = null
                    device = null
                }
                camera.close()
                Handler(Looper.getMainLooper()).post {
                    if (!closed) onState("Kamera error $error")
                }
            }
        }, handler)
    }

    private fun CaptureRequest.Builder.apply(exposureNs: Long, iso: Int, focus: Float, clamp: Boolean = true) {
        whiteBalance()
        // Data tambahan untuk DNG: peta vignetting dan koreksi hot pixel.
        if (raw) set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
        if (chars.get(CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES)?.contains(CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY) == true)
            set(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY)
        if (raw && chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_HOT_PIXEL_MAP_MODES)?.contains(true) == true)
            set(CaptureRequest.STATISTICS_HOT_PIXEL_MAP_MODE, true)
        if (minFocus > 0f) {
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            set(CaptureRequest.LENS_FOCUS_DISTANCE, focus)
        }
        if (manual) {
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            val e = if (clamp) exposureNs.coerceIn(expRange!!.lower, expRange.upper) else exposureNs
            set(CaptureRequest.SENSOR_EXPOSURE_TIME, e)
            set(CaptureRequest.SENSOR_FRAME_DURATION, e)
            set(CaptureRequest.SENSOR_SENSITIVITY, iso.coerceIn(minIso, maxIso))
        }
    }

    /**
     * Ambil dark frame RAW dengan lensa tertutup. Disimpan sebagai sampel sensor
     * packed 16-bit untuk eksposur per-segmen (maksimum 30 detik), ISO, dan lensa ini.
     */
    fun captureDarkFrame(seconds: Double, iso: Int, focus: Float): String {
        if (!raw || !manual) return "Dark frame memerlukan kamera RAW dan kontrol manual"
        val s = session ?: return "Kamera belum siap"
        val output = reader ?: return "Kamera RAW belum siap"
        val parts = kotlin.math.ceil(seconds / 30.0).toInt().coerceAtLeast(1)
        val segmentSeconds = seconds / parts
        val exposureNs = (segmentSeconds * 1e9).toLong().coerceIn(expRange!!.lower, expRange.upper)
        val actualIso = iso.coerceIn(minIso, maxIso)
        return try {
            s.stopRepeating()
            while (true) (images.poll() ?: break).close()
            val request = device!!.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(output.surface)
                apply(exposureNs, actualIso, focus, false)
            }.build()
            val results = LinkedBlockingQueue<TotalCaptureResult>()
            s.capture(request, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(cs: CameraCaptureSession, r: CaptureRequest, t: TotalCaptureResult) { results.put(t) }
            }, handler)
            val wait = (segmentSeconds * 2 + 10).toLong()
            val result = results.poll(wait, TimeUnit.SECONDS)
                ?: throw IllegalStateException("Metadata dark frame tidak diterima")
            val stamp = result.get(CaptureResult.SENSOR_TIMESTAMP)
            var image: Image
            while (true) {
                image = images.poll(wait, TimeUnit.SECONDS)
                    ?: throw IllegalStateException("Dark frame tidak diterima")
                if (stamp == null || image.timestamp == stamp) break
                image.close()
            }
            image.use {
                val plane = it.planes[0]
                val data = plane.buffer.duplicate().order(ByteOrder.nativeOrder())
                val path = darkFrameFile(segmentSeconds, actualIso, it.width, it.height)
                val temp = File(path.parentFile, path.name + ".tmp")
                java.io.DataOutputStream(temp.outputStream().buffered()).use { out ->
                    for (y in 0 until it.height) for (x in 0 until it.width) {
                        val offset = data.position() + y * plane.rowStride + x * plane.pixelStride
                        out.writeShort(data.getShort(offset).toInt() and 0xffff)
                    }
                }
                if (path.exists()) path.delete()
                if (!temp.renameTo(path)) throw IllegalStateException("Dark frame gagal disimpan")
                "Kalibrasi dark frame tersimpan • $segmentSeconds detik • ISO $actualIso"
            }
        } catch (e: Throwable) {
            try { s.abortCaptures() } catch (_: Exception) {}
            "Gagal mengambil dark frame: ${e.message}"
        }
    }

    private fun darkFrameFile(seconds: Double, iso: Int, width: Int, height: Int): File {
        val key = "${id}_${width}x${height}_${iso}_${(seconds * 1e9).toLong()}"
            .replace(Regex("[^A-Za-z0-9_.-]"), "_")
        return File(context.filesDir, "darkframe_$key.raw")
    }

    private fun loadDarkFrame(seconds: Double, iso: Int, width: Int, height: Int): ShortArray? {
        val file = darkFrameFile(seconds, iso, width, height)
        if (!file.isFile || file.length() != width.toLong() * height * 2L) return null
        return try {
            val values = ShortArray(width * height)
            java.io.DataInputStream(file.inputStream().buffered()).use { input ->
                for (i in values.indices) values[i] = input.readUnsignedShort().toShort()
            }
            values
        } catch (_: Exception) { null }
    }

    /** Burst cepat hanya bila satu eksposur cukup, tanpa stacking. */
    fun canSnap(seconds: Double) = !manual || seconds <= minOf(maxExposure, 30.0)

    /** Satu foto dengan pengaturan Pro: DNG bila HP mendukung RAW. Live view tetap berjalan. */
    fun snap(seconds: Double, iso: Int, focus: Float): String {
        val s = session ?: return "Gagal: kamera belum siap"
        val output = reader ?: return "Gagal: kamera belum siap"
        return try {
            while (true) (images.poll() ?: break).close()
            val request = device!!.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(output.surface)
                apply((seconds * 1e9).toLong(), iso, focus)
                if (!raw) set(CaptureRequest.JPEG_ORIENTATION, chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0)
            }.build()
            val results = LinkedBlockingQueue<TotalCaptureResult>()
            s.capture(request, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(cs: CameraCaptureSession, r: CaptureRequest, t: TotalCaptureResult) { results.put(t) }
            }, handler)
            val wait = (maxExposure * 2 + 5).toLong()
            val result = results.poll(wait, TimeUnit.SECONDS) ?: throw IllegalStateException("metadata tidak diterima")
            val stamp = result.get(CaptureResult.SENSOR_TIMESTAMP)
            var image: Image
            while (true) {
                image = images.poll(wait, TimeUnit.SECONDS) ?: throw IllegalStateException("foto tidak diterima")
                if (stamp == null || image.timestamp == stamp) break
                image.close()
            }
            saveLater(image, result)
        } catch (e: Throwable) {
            "Gagal: ${e.message}"
        }
    }

    /**
     * Gabungkan peta cacat dari sensor dengan deteksi outlier spasial pada RAW.
     * Pembanding selalu memakai sampel CFA/Bayer sewarna (jarak 2 piksel), bukan
     * piksel RGB hasil demosaic. Kandidat yang memiliki dukungan terang di sekitar
     * langsung dilindungi agar detail/bintang tidak mudah dianggap hot pixel.
     */
    private fun hotPixelIndices(
        width: Int,
        height: Int,
        result: TotalCaptureResult,
        pixelAt: (Int, Int) -> Int,
        blackAt: (Int, Int) -> Int
    ): Set<Int> {
        val indices = HashSet<Int>()
        val points = result.get(CaptureResult.STATISTICS_HOT_PIXEL_MAP)
        val sensorSize = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        if (points != null && sensorSize != null && sensorSize.width > 0 && sensorSize.height > 0) {
            for (point in points) {
                val x = (point.x.toLong() * width / sensorSize.width).toInt()
                val y = (point.y.toLong() * height / sensorSize.height).toInt()
                if (x in 2 until width - 2 && y in 2 until height - 2)
                    indices.add(y * width + x)
            }
            // Bila kamera menyediakan peta resmi (termasuk peta kosong), percayai
            // metadata sensor. Hindari pemindaian jutaan piksel yang memperlambat DNG.
            return indices
        }

        // Tanpa peta dari sensor, andalkan koreksi hot pixel hardware agar simpan tetap cepat.
        return indices
    }

    /**
     * Jalur cepat foto tunggal: serahkan Image RAW langsung ke implementasi native
     * DngCreator. Hindari pemindaian/interpolasi jutaan piksel pada thread kamera.
     * Koreksi hot-pixel hardware tetap diminta pada CaptureRequest.
     */
    private fun saveSingleDng(image: Image, result: TotalCaptureResult): String {
        val rotation = when (chars.get(CameraCharacteristics.SENSOR_ORIENTATION)) {
            90 -> ExifInterface.ORIENTATION_ROTATE_90
            180 -> ExifInterface.ORIENTATION_ROTATE_180
            270 -> ExifInterface.ORIENTATION_ROTATE_270
            else -> ExifInterface.ORIENTATION_NORMAL
        }
        // Thumbnail hanya mengambil sebagian kecil piksel, jadi cepat.
        val plane = image.planes[0]
        val data = plane.buffer.duplicate().order(ByteOrder.nativeOrder())
        val pattern = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)!!
        val black = FloatArray(4) { pattern.getOffsetForIndex(it % 2, it / 2).toFloat() }
        val white = chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)!!
        val small = makeRawThumbnail(image.width, image.height,
            { i -> data.getShort(i / image.width * plane.rowStride + i % image.width * plane.pixelStride).toInt() and 0xffff },
            black, white, result)
        val saved = save("dng", "image/x-adobe-dng") { stream ->
            DngCreator(chars, result).use { creator ->
                creator.setOrientation(rotation)
                creator.writeImage(stream, image)
            }
        }
        thumbnail = rotateThumbnail(small)
        return saved
    }

    /** Rana langsung bebas; file ditulis oleh thread terpisah. */
    private fun saveLater(image: Image, result: TotalCaptureResult): String {
        slots.acquire()
        val job = Runnable {
            val message = try {
                val start = SystemClock.elapsedRealtime()
                val saved = image.use { if (raw) saveSingleDng(it, result) else saveSingleJpeg(it) }
                saved + " • disimpan %.1fs".format((SystemClock.elapsedRealtime() - start) / 1000.0)
            } catch (e: Throwable) {
                "Gagal menyimpan: ${e.message}"
            } finally {
                slots.release()
            }
            onSaved?.invoke(message)
        }
        if (saver.isShutdown) job.run() else saver.execute(job)
        return "Foto diambil, menyimpan…"
    }

    private fun saveSingleJpeg(image: Image): String {
        val buffer = image.planes[0].buffer
        val bytes = ByteArray(buffer.remaining()).also { buffer.get(it) }
        val saved = save("jpg", "image/jpeg") { it.write(bytes) }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = 8 })
            ?.let { thumbnail = rotateThumbnail(it) }
        return saved
    }

    /** Gain putih untuk suhu tertentu, dari kalibrasi warna sensor (metode DNG). Null bila tidak tersedia. */
    private fun sensorGains(k: Int): Pair<Float, Float>? {
        val first = chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1) ?: return null
        val second = chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)
        fun kelvinOf(light: Int?) = when (light) {
            3, 17 -> 2856.0
            23 -> 5003.0
            20 -> 5503.0
            22 -> 7504.0
            else -> 6504.0
        }
        val t1 = kelvinOf(chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1))
        val t2 = kelvinOf(chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt())
        // Bobot matriks kedua, diinterpolasi terhadap 1/Kelvin.
        val weight = if (second == null || t1 == t2) 0.0 else ((1.0 / k - 1 / t1) / (1 / t2 - 1 / t1)).coerceIn(0.0, 1.0)

        // Titik putih benda hitam (pendekatan Kim dkk.) dalam xy, lalu XYZ.
        val t = k.toDouble()
        val x = if (t <= 4000) -0.2661239e9 / (t * t * t) - 0.2343589e6 / (t * t) + 0.8776956e3 / t + 0.179910
            else -3.0258469e9 / (t * t * t) + 2.1070379e6 / (t * t) + 0.2226347e3 / t + 0.240390
        val y = when {
            t <= 2222 -> -1.1063814 * x * x * x - 1.34811020 * x * x + 2.18555832 * x - 0.20219683
            t <= 4000 -> -0.9549476 * x * x * x - 1.37418593 * x * x + 2.09137015 * x - 0.16748867
            else -> 3.0817580 * x * x * x - 5.87338670 * x * x + 3.75112997 * x - 0.37001483
        }
        val xyz = doubleArrayOf(x / y, 1.0, (1 - x - y) / y)

        fun multiply(m: android.hardware.camera2.params.ColorSpaceTransform, v: DoubleArray) =
            DoubleArray(3) { row -> (0..2).sumOf { m.getElement(it, row).toDouble() * v[it] } }
        fun neutralFor(m: android.hardware.camera2.params.ColorSpaceTransform,
                       calibration: android.hardware.camera2.params.ColorSpaceTransform?): DoubleArray {
            val reference = multiply(m, xyz)
            return if (calibration == null) reference else multiply(calibration, reference)
        }
        val n1 = neutralFor(first, chars.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1))
        val n2 = if (second == null) n1 else neutralFor(second, chars.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2))
        val neutral = DoubleArray(3) { n1[it] * (1 - weight) + n2[it] * weight }
        if (neutral.any { it <= 0.01 }) return null
        return (neutral[1] / neutral[0]).toFloat() to (neutral[1] / neutral[2]).toFloat()
    }

    private fun CaptureRequest.Builder.whiteBalance() {
        val matrix = transform
        val gains = sensorGains(kelvin)
        if (postProcessing && matrix != null && gains != null) {
            set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
            set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
            set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, matrix)
            // Gain terkecil dijaga 1.0 sesuai syarat Camera2.
            val (red, blue) = gains
            val base = minOf(1f, red, blue)
            set(CaptureRequest.COLOR_CORRECTION_GAINS, android.hardware.camera2.params.RggbChannelVector(
                red / base, 1f / base, 1f / base, blue / base))
        } else {
            val mode = if (postProcessing && gains != null) CaptureRequest.CONTROL_AWB_MODE_AUTO
                else if (kelvin < 3500) CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT
                else if (kelvin < 4500) CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT
                else if (kelvin < 6000) CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT
                else CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT
            if (chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)?.contains(mode) == true) {
                set(CaptureRequest.CONTROL_AWB_MODE, mode)
            }
        }
    }

    fun updatePreview(seconds: Double, iso: Int, focus: Float) {
        try {
            val b = device?.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW) ?: return
            b.addTarget(preview!!)
            b.apply(100_000_000L, iso, focus)
            if (manual) {
                val sensor = minOf(12000, maxIso)
                if (android.os.Build.VERSION.SDK_INT >= 24) chars.get(CameraCharacteristics.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE)?.let {
                    b.set(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST, (1_200_000 / sensor).coerceIn(it.lower, it.upper))
                }
            }
            session?.setRepeatingRequest(b.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(cs: CameraCaptureSession, r: CaptureRequest, t: TotalCaptureResult) {
                    if (transform == null && postProcessing) {
                        transform = t.get(CaptureResult.COLOR_CORRECTION_TRANSFORM) ?: return
                        updatePreview(seconds, iso, focus)
                    }
                }
            }, handler)
        } catch (_: Exception) {}
    }

    fun capture(seconds: Double, iso: Int, focus: Float, brighten: Boolean, onProgress: (Int, Int) -> Unit): String {
        val s = session ?: return "Kamera belum siap"
        var total = frames(seconds)
        stars = emptyList()
        dx = 0
        dy = 0
        starRotation = 0.0
        var sum: IntArray? = null
        var w = 0
        var h = 0
        var last: TotalCaptureResult? = null
        var darkFrame: ShortArray? = null
        try {
            s.stopRepeating()
            // Hindari System.gc() paksa: jeda GC penuh dapat terjadi tepat sebelum
            // eksposur panjang dan tidak membebaskan buffer yang masih direferensikan.
            while (true) (images.poll() ?: break).close()
            val request = device!!.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader!!.surface)
                apply((seconds / total * 1e9).toLong(), iso, focus)
            }.build()
            fun shot(req: CaptureRequest, wait: Long): Pair<Image, TotalCaptureResult>? {
                val results = LinkedBlockingQueue<TotalCaptureResult>()
                val failed = java.util.concurrent.atomic.AtomicBoolean(false)
                s.capture(req, object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(cs: CameraCaptureSession, r: CaptureRequest, t: TotalCaptureResult) { results.put(t) }
                    override fun onCaptureFailed(cs: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) { failed.set(true) }
                }, handler)
                val deadline = SystemClock.elapsedRealtime() + wait * 1000
                fun alive() = !closed && !failed.get() && SystemClock.elapsedRealtime() < deadline
                var result: TotalCaptureResult? = null
                while (result == null) {
                    if (!alive()) return null
                    result = results.poll(200, TimeUnit.MILLISECONDS)
                }
                val stamp = result.get(CaptureResult.SENSOR_TIMESTAMP)
                while (alive()) {
                    val image = images.poll(200, TimeUnit.MILLISECONDS) ?: continue
                    // Gambar sisa frame lain dibuang agar tidak tertukar.
                    if (stamp == null || image.timestamp == stamp) return image to result
                    image.close()
                }
                return null
            }

            var direct: Pair<Image, TotalCaptureResult>? = null
            var active = request
            var wait = (maxExposure * 2 + 10).toLong()
            var sumLight = brighten
            // Di atas 30 detik dibagi menjadi potongan maks. 30 detik (45 = 2x22,5; 60 = 2x30).
            val parts = kotlin.math.ceil(seconds / 30.0).toInt().coerceAtLeast(1)
            val chunk = seconds / parts
            if (force && manual && (total > 1 || parts > 1) && chunk < rejected) {
                val ns = (chunk * 1e9).toLong()
                val start = SystemClock.elapsedRealtime()
                try {
                    val long = device!!.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(reader!!.surface)
                        apply(ns, iso, focus, false)
                    }.build()
                    direct = shot(long, (chunk * 3 + 10).toLong())
                    active = long
                } catch (_: Exception) {}
                // Sensor harus melaporkan durasi yang diminta DAN waktu nyata harus cukup.
                val actual = direct?.second?.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
                if (actual >= ns * 9 / 10 && SystemClock.elapsedRealtime() - start >= chunk * 900) {
                    total = parts
                    wait = (chunk * 3 + 10).toLong()
                    // Potongan harus dijumlahkan agar terangnya setara durasi penuh.
                    if (parts > 1) sumLight = true
                } else {
                    rejected = chunk
                    active = request
                    direct?.first?.close()
                    direct = null
                    s.abortCaptures()
                    Thread.sleep(500)
                    while (true) (images.poll() ?: break).close()
                }
            }
            var exposed = 0L
            for (n in 1..total) {
                val first = direct
                direct = null
                val (image, result) = first ?: shot(active, wait) ?: throw IllegalStateException("frame $n tidak diterima")
                exposed += result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
                if (raw && total == 1 && !darkFrameFile(chunk, iso, image.width, image.height).isFile)
                    return saveLater(image, result)
                image.use {
                    w = it.width
                    h = it.height
                    val plane = it.planes[0]
                    if (raw) {
                        val acc = sum ?: newBuffer(w.toLong() * h, (darkFrame?.size?.toLong() ?: 0L) * 2L).also { a -> sum = a }
                        val data = plane.buffer.duplicate().order(ByteOrder.nativeOrder())
                        val base = data.position()
                        val rowStride = plane.rowStride
                        val pixelStride = plane.pixelStride
                        if (darkFrame == null) {
                            val partsForDark = kotlin.math.ceil(seconds / 30.0).toInt().coerceAtLeast(1)
                            darkFrame = loadDarkFrame(seconds / partsForDark, iso, w, h)
                        }
                        val darkValues = darkFrame
                        val blackPattern = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
                        val black00 = blackPattern?.getOffsetForIndex(0, 0)?.toInt() ?: 0
                        val black10 = blackPattern?.getOffsetForIndex(1, 0)?.toInt() ?: 0
                        val black01 = blackPattern?.getOffsetForIndex(0, 1)?.toInt() ?: 0
                        val black11 = blackPattern?.getOffsetForIndex(1, 1)?.toInt() ?: 0
                        fun px(x: Int, y: Int): Int {
                            val offset = base + y * rowStride + x * pixelStride
                            require(offset >= base && offset + 1 < data.limit()) { "Buffer RAW tidak lengkap" }
                            val rawValue = data.getShort(offset).toInt() and 0xffff
                            val dark = darkValues?.get(y * w + x)?.toInt()?.and(0xffff) ?: return rawValue
                            val blackLevel = when {
                                (y and 1) == 0 && (x and 1) == 0 -> black00
                                (y and 1) == 0 -> black10
                                (x and 1) == 0 -> black01
                                else -> black11
                            }
                            return (rawValue - (dark - blackLevel).coerceAtLeast(0)).coerceAtLeast(blackLevel)
                        }
                        if (align) { if (n == 1) stars = findStars(w, h, ::px) else track(w, h, ::px) }

                        // Jalur merge utama dibuat inline agar tidak memanggil fungsi px()
                        // dan CameraCharacteristics untuk setiap sampel RAW (jutaan kali).
                        val maxOffset = data.limit() - 2
                        val centerX = (w - 1) * 0.5
                        val centerY = (h - 1) * 0.5
                        val cosA = kotlin.math.cos(starRotation)
                        val sinA = kotlin.math.sin(starRotation)
                        for (y in 0 until h) {
                            // Transform dihitung per sel Bayer 2x2 agar kanal CFA tetap sewarna.
                            val cellY = y and -2
                            val targetRow = y * w
                            for (x in 0 until w) {
                                val cellX = x and -2
                                val rx = cellX - centerX
                                val ry = cellY - centerY
                                val mappedX = centerX + cosA * rx - sinA * ry + dx
                                val mappedY = centerY + sinA * rx + cosA * ry + dy
                                val sourceX = ((kotlin.math.round(mappedX / 2.0).toInt() * 2) + (x and 1))
                                    .coerceIn(x and 1, w - 1 - ((w - 1 - (x and 1)) and 1))
                                val sourceY = ((kotlin.math.round(mappedY / 2.0).toInt() * 2) + (y and 1))
                                    .coerceIn(y and 1, h - 1 - ((h - 1 - (y and 1)) and 1))
                                val sourceRow = base + sourceY * rowStride
                                val offset = sourceRow + sourceX * pixelStride
                                if (offset < base || offset > maxOffset)
                                    throw IllegalStateException("Buffer RAW tidak lengkap")
                                val rawValue = data.getShort(offset).toInt() and 0xffff
                                val index = sourceY * w + sourceX
                                val dark = darkValues?.get(index)
                                val value = if (dark == null) rawValue else {
                                    val blackLevel = when {
                                        (sourceY and 1) == 0 && (sourceX and 1) == 0 -> black00
                                        (sourceY and 1) == 0 -> black10
                                        (sourceX and 1) == 0 -> black01
                                        else -> black11
                                    }
                                    (rawValue - ((dark.toInt() and 0xffff) - blackLevel).coerceAtLeast(0))
                                        .coerceAtLeast(blackLevel)
                                }
                                acc[targetRow + x] += value
                            }
                        }
                    } else {
                        val bytes = ByteArray(plane.buffer.remaining()).also { b -> plane.buffer.get(b) }
                        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                            ?: throw IllegalStateException("JPEG dari kamera tidak bisa dibaca")
                        val acc = sum ?: newBuffer(w.toLong() * h * 3, w.toLong() * h * 4).also { a -> sum = a }
                        val row = IntArray(w)
                        for (y in 0 until h) {
                            bitmap.getPixels(row, 0, w, 0, y, w, 1)
                            for (x in 0 until w) for (c in 0..2) acc[(y * w + x) * 3 + c] += (row[x] shr (16 - c * 8)) and 255
                        }
                        bitmap.recycle()
                    }
                }
                last = result
                onProgress(n, total)
            }
            val saved = if (raw) saveDng(sum!!, w, h, total, sumLight, last!!) else saveJpeg(sum!!, w, h, total, sumLight)
            // Laporkan jumlah waktu eksposur yang benar-benar dikembalikan sensor.
            return saved + " %.1f MP".format(w * h / 1e6) + " (${total} frame, total sensor ${"%.1f".format(exposed / 1e9)}s dari ${"%.1f".format(seconds)}s)"
        } catch (e: Throwable) {
            try { s.abortCaptures() } catch (_: Exception) {}
            while (true) (images.poll() ?: break).close()
            return "Gagal: ${e.message}"
        }
    }

    private fun block(x: Int, y: Int, px: (Int, Int) -> Int) =
        minOf(minOf(px(x, y), px(x + 1, y)), minOf(px(x, y + 1), px(x + 1, y + 1)))

    private fun findStars(w: Int, h: Int, px: (Int, Int) -> Int): List<Pair<Int, Int>> {
        var mean = 0L
        var count = 0
        for (y in 0 until h - 1 step 16) for (x in 0 until w - 1 step 16) { mean += block(x, y, px); count++ }
        val threshold = mean / count * 3 / 2 + 8
        val found = ArrayList<Triple<Int, Int, Int>>()
        for (y in 64 until h - 64 step 2) for (x in 64 until w - 64 step 2) {
            val v = block(x, y, px)
            if (v > threshold) found.add(Triple(x, y, v))
        }
        return found.sortedByDescending { it.third }.take(200).map { it.first to it.second }
    }

    /**
     * Estimasi pergeseran dan rotasi bidang bintang terhadap frame pertama.
     * Pencarian memakai sampel CFA 2x2, sehingga pengukuran tidak mencampur
     * warna Bayer. Rotasi dibatasi agar frame buruk tidak menggeser hasil jauh.
     */
    private fun track(w: Int, h: Int, px: (Int, Int) -> Int) {
        if (stars.size < 8) return
        val centerX = (w - 1) * 0.5
        val centerY = (h - 1) * 0.5
        var best = Long.MIN_VALUE
        var bestX = dx
        var bestY = dy
        var bestRotation = starRotation
        // Pencarian lokal: ±8 px dan ±2° dari estimasi frame sebelumnya.
        for (angleStep in -4..4) {
            val angle = starRotation + Math.toRadians(angleStep * 0.5)
            val c = kotlin.math.cos(angle)
            val s = kotlin.math.sin(angle)
            for (oy in dy - 8..dy + 8 step 2) {
                for (ox in dx - 8..dx + 8 step 2) {
                    var score = 0L
                    var valid = 0
                    for ((x, y) in stars) {
                        val rx = x - centerX
                        val ry = y - centerY
                        val sx = (centerX + c * rx - s * ry + ox).toInt() and -2
                        val sy = (centerY + s * rx + c * ry + oy).toInt() and -2
                        if (sx >= 0 && sy >= 0 && sx + 1 < w && sy + 1 < h) {
                            score += block(sx, sy, px).toLong()
                            valid++
                        }
                    }
                    if (valid >= stars.size * 3 / 4 && score > best) {
                        best = score
                        bestX = ox
                        bestY = oy
                        bestRotation = angle
                    }
                }
            }
        }
        if (best != Long.MIN_VALUE) {
            dx = bestX
            dy = bestY
            starRotation = bestRotation
        }
    }

    private fun saveDng(sum: IntArray, w: Int, h: Int, n: Int, brighten: Boolean, result: TotalCaptureResult): String {
        val pattern = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)!!
        // Level per frame lebih akurat daripada nilai statis, bila perangkat melaporkannya.
        val dynamic = result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
        val black = FloatArray(4) { dynamic?.get(it) ?: pattern.getOffsetForIndex(it % 2, it / 2).toFloat() }
        val white = result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)
            ?: chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)!!
        fun baseValue(i: Int): Int {
            val v = if (brighten) sum[i] - Math.round(black[(i / w % 2) * 2 + i % w % 2] * (n - 1))
                else (sum[i] + n / 2) / n
            return v.coerceIn(0, white)
        }
        val hotPixels = hotPixelIndices(w, h, result, { x, y -> baseValue(y * w + x) }) { x, y ->
            black[(y and 1) * 2 + (x and 1)].toInt()
        }
        fun value(i: Int): Int {
            val x = i % w
            val y = i / w
            if (hotPixels.isEmpty() || i !in hotPixels || x < 2 || y < 2 || x >= w - 2 || y >= h - 2)
                return baseValue(i)
            val neighbors = intArrayOf(baseValue(i - 2), baseValue(i + 2), baseValue(i - 2 * w), baseValue(i + 2 * w))
            neighbors.sort()
            return (neighbors[1] + neighbors[2]) / 2
        }
        val rotation = when (chars.get(CameraCharacteristics.SENSOR_ORIENTATION)) {
            90 -> ExifInterface.ORIENTATION_ROTATE_90
            180 -> ExifInterface.ORIENTATION_ROTATE_180
            270 -> ExifInterface.ORIENTATION_ROTATE_270
            else -> ExifInterface.ORIENTATION_NORMAL
        }
        val small = makeRawThumbnail(w, h, ::value, black, white, result)
        val saved = save("dng", "image/x-adobe-dng") { stream ->
            DngCreator(chars, result).use { it.setOrientation(rotation); // Piksel dibuat saat ditulis, jadi tidak perlu salinan seukuran gambar di RAM.
                var position = 0L
                val pixels = object : java.io.InputStream() {
                    override fun read(): Int {
                        if (position >= w * h * 2L) return -1
                        val v = value((position / 2).toInt())
                        // Urutan byte native (little endian), sama seperti buffer sensor.
                        val byte = if (position % 2 == 0L) v and 255 else v shr 8
                        position++
                        return byte
                    }
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (position >= w * h * 2L) return -1
                        if (len == 0) return 0
                        val count = minOf(len.toLong(), w * h * 2L - position).toInt()
                        val end = off + count
                        var out = off
                        while (out + 1 < end) {
                            val v = value((position / 2).toInt())
                            b[out++] = (v and 255).toByte()
                            b[out++] = (v ushr 8).toByte()
                            position += 2
                        }
                        if (out < end) {
                            val v = value((position / 2).toInt())
                            b[out] = (v and 255).toByte()
                            position++
                        }
                        return count
                    }
                }
                it.writeInputStream(stream, Size(w, h), pixels, 0) }
        }
        thumbnail = rotateThumbnail(small)
        return saved
    }

    private fun saveJpeg(sum: IntArray, w: Int, h: Int, n: Int, brighten: Boolean): String {
        val d = if (brighten) 1 else n
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val row = IntArray(w)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = (y * w + x) * 3
                row[x] = Color.rgb(minOf(sum[i] / d, 255), minOf(sum[i + 1] / d, 255), minOf(sum[i + 2] / d, 255))
            }
            bitmap.setPixels(row, 0, w, 0, y, w, 1)
        }
        val saved = save("jpg", "image/jpeg") { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        val scaled = Bitmap.createScaledBitmap(bitmap, 640, (640.0 * h / w).toInt().coerceAtLeast(1), true)
        thumbnail = rotateThumbnail(scaled)
        bitmap.recycle()
        return saved
    }


    private fun makeRawThumbnail(w: Int, h: Int, value: (Int) -> Int, black: FloatArray, white: Int, result: TotalCaptureResult): Bitmap {
        val cfa = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0
        val rx = cfa % 2
        val ry = cfa / 2 % 2
        val neutral = result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)
        fun gain(i: Int) = neutral?.let { it[1].toDouble() / it[i].toDouble().coerceAtLeast(0.05) } ?: 1.0
        val redGain = gain(0)
        val blueGain = gain(2)
        val step = maxOf(2, (w / 640 / 2) * 2)
        val outW = (w / step).coerceAtLeast(1)
        val outH = (h / step).coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        fun sample(x: Int, y: Int, gain: Double = 1.0): Int {
            val rawValue = value(y * w + x)
            val blackLevel = black[(y and 1) * 2 + (x and 1)].toInt()
            val range = (white - blackLevel).coerceAtLeast(1)
            val linear = ((rawValue - blackLevel).toDouble() / range * gain).coerceIn(0.0, 1.0)
            return (Math.pow(linear, 1.0 / 2.2) * 255.0).toInt()
        }
        for (j in 0 until outH) for (i in 0 until outW) {
            val x = (i * step).coerceAtMost(w - 2)
            val y = (j * step).coerceAtMost(h - 2)
            bitmap.setPixel(i, j, Color.rgb(sample(x + rx, y + ry, redGain),
                (sample(x + 1 - rx, y + ry) + sample(x + rx, y + 1 - ry)) / 2,
                sample(x + 1 - rx, y + 1 - ry, blueGain)))
        }
        return bitmap
    }

    private fun rotateThumbnail(bitmap: Bitmap): Bitmap {
        val degrees = (chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0).toFloat()
        if (degrees == 0f) return bitmap
        val matrix = Matrix().apply { postRotate(degrees) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true).also {
            if (it !== bitmap) bitmap.recycle()
        }
    }

    private fun newBuffer(count: Long, extra: Long): IntArray {
        val runtime = Runtime.getRuntime()
        val free = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())
        // Sisakan 32 MB untuk preview dan tampilan.
        if (count > Int.MAX_VALUE || count * 4 + extra + 32_000_000L > free)
            throw IllegalStateException("Memori HP tidak cukup untuk resolusi ini")
        return IntArray(count.toInt())
    }

    private fun save(ext: String, mime: String, write: (OutputStream) -> Unit): String {
        val name = "Nyx_${System.currentTimeMillis()}.$ext"
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/NyxCamera")
            }
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)!!
            try {
                (context.contentResolver.openOutputStream(uri)
                    ?: throw IllegalStateException("Berkas tidak dapat dibuka")).use(write)
            } catch (e: Throwable) {
                context.contentResolver.delete(uri, null, null)
                throw e
            }
            lastSavedUri = uri
        } else {
            val dir = context.getExternalFilesDir(Environment.DIRECTORY_PICTURES)
                ?: context.filesDir
            if (!dir.exists() && !dir.mkdirs()) throw IllegalStateException("Folder penyimpanan tidak dapat dibuat")
            val file = File(dir, name)
            try {
                file.outputStream().use(write)
            } catch (e: Throwable) {
                file.delete()
                throw e
            }
            lastSavedUri = Uri.fromFile(file)
        }
        return "Tersimpan: $name"
    }

    fun close() {
        if (closed) return
        closed = true
        val oldSession = session
        val oldDevice = device
        val oldReader = reader
        val oldPreview = preview
        try { jpegReader?.close() } catch (_: Exception) {}
        jpegReader = null
        session = null
        device = null
        reader = null
        preview = null
        try { oldSession?.stopRepeating() } catch (_: Exception) {}
        try { oldSession?.close() } catch (_: Exception) {}
        try { oldDevice?.close() } catch (_: Exception) {}
        while (true) {
            val image = images.poll() ?: break
            try { image.close() } catch (_: Exception) {}
        }
        saver.execute { try { oldReader?.close() } catch (_: Exception) {} }
        saver.shutdown()
        try { oldPreview?.release() } catch (_: Exception) {}
        thread.quitSafely()
    }
}
