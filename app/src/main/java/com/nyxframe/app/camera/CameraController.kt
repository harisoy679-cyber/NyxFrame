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
    var thumbnail: Bitmap? = null
    @Volatile var lastSavedUri: Uri? = null
    private var transform: android.hardware.camera2.params.ColorSpaceTransform? = null
    var align = true
    val force = true
    private var stars = listOf<Pair<Int, Int>>()
    private var dx = 0
    private var dy = 0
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
    val raw = CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW in caps &&
        ((map.getOutputSizes(ImageFormat.RAW_SENSOR)?.isNotEmpty() == true) ||
            (map.getHighResolutionOutputSizes(ImageFormat.RAW_SENSOR)?.isNotEmpty() == true))

    private val thread = HandlerThread("cam").apply { start() }
    private val handler = Handler(thread.looper)
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var preview: Surface? = null
    @Volatile private var closed = false
    private val images = LinkedBlockingQueue<Image>()

    fun frames(seconds: Double) = if (manual) ceil(seconds / maxExposure - 1e-6).toInt().coerceIn(1, 450) else 16

    fun open(texture: SurfaceTexture, onState: (String) -> Unit) {
        check(!closed) { "CameraController sudah ditutup; buat controller baru" }
        val format = if (raw) ImageFormat.RAW_SENSOR else ImageFormat.JPEG
        // Gunakan ukuran sensor RAW terbesar yang benar-benar dilaporkan perangkat.
        // Gabungkan regular dan high-resolution outputs, lalu hilangkan duplikasi.
        val sizes = ((map.getOutputSizes(format) ?: emptyArray()).toList() +
            (map.getHighResolutionOutputSizes(format) ?: emptyArray()).toList())
            .distinctBy { it.width to it.height }
        // Sisakan headroom untuk accumulator, buffer DNG/JPEG, bitmap, dan runtime.
        // Jangan memilih resolusi sensor yang berisiko membuat proses aplikasi kehabisan RAM.
        val bytesPerPixelBudget = if (raw) 8L else 20L
        val memoryBudget = Runtime.getRuntime().maxMemory() * 6L / 10L
        val size = sizes
            .filter { it.width.toLong() * it.height.toLong() * bytesPerPixelBudget <= memoryBudget }
            .maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: throw IllegalStateException("Resolusi kamera terlalu besar untuk memori yang tersedia")
        val view = map.getOutputSizes(SurfaceTexture::class.java)
            .filter { it.width <= 1920 && it.width * 3 == it.height * 4 }
            .maxByOrNull { it.width } ?: Size(640, 480)
        texture.setDefaultBufferSize(view.width, view.height)
        preview = Surface(texture)
        reader = ImageReader.newInstance(size.width, size.height, format, 2).apply {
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
        manager.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (closed) {
                    camera.close()
                    return
                }
                device = camera
                @Suppress("DEPRECATION")
                camera.createCaptureSession(listOf(preview!!, reader!!.surface), object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        if (closed || device !== camera) {
                            s.close()
                            return
                        }
                        session = s
                        Handler(Looper.getMainLooper()).post { onState("Siap") }
                    }
                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        Handler(Looper.getMainLooper()).post { onState("Konfigurasi kamera gagal") }
                    }
                }, handler)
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

    // Perkiraan warna benda hitam (Tanner Helland) untuk suhu tertentu.
    private fun tint(k: Int): DoubleArray {
        val t = k / 100.0
        val r = if (t <= 66) 255.0 else 329.7 * Math.pow(t - 60, -0.1332)
        val g = if (t <= 66) 99.47 * Math.log(t) - 161.12 else 288.12 * Math.pow(t - 60, -0.0755)
        val b = if (t >= 66) 255.0 else 138.52 * Math.log(t - 10) - 305.04
        return doubleArrayOf(r.coerceIn(1.0, 255.0), g.coerceIn(1.0, 255.0), b.coerceIn(1.0, 255.0))
    }

    private fun CaptureRequest.Builder.whiteBalance() {
        val matrix = transform
        if (postProcessing && matrix != null) {
            val ref = tint(5500)
            val now = tint(kelvin)
            val red = 2.0 * (ref[0] / ref[1]) / (now[0] / now[1])
            val blue = 1.7 * (ref[2] / ref[1]) / (now[2] / now[1])
            set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
            set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
            set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, matrix)
            set(CaptureRequest.COLOR_CORRECTION_GAINS, android.hardware.camera2.params.RggbChannelVector(
                red.toFloat().coerceAtLeast(1f), 1f, 1f, blue.toFloat().coerceAtLeast(1f)))
        } else {
            val mode = if (postProcessing) CaptureRequest.CONTROL_AWB_MODE_AUTO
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
            b.apply((minOf(seconds, 0.1) * 1e9).toLong(), iso, focus)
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
        var sum: IntArray? = null
        var w = 0
        var h = 0
        var last: TotalCaptureResult? = null
        try {
            s.stopRepeating()
            System.gc()
            while (true) (images.poll() ?: break).close()
            val request = device!!.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader!!.surface)
                apply((seconds / total * 1e9).toLong(), iso, focus)
            }.build()
            fun shot(req: CaptureRequest, wait: Long): Pair<Image, TotalCaptureResult>? {
                val results = LinkedBlockingQueue<TotalCaptureResult>(2)
                s.capture(req, object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(cs: CameraCaptureSession, r: CaptureRequest, t: TotalCaptureResult) {
                        results.offer(t)
                    }
                }, handler)

                // ImageReader dan CaptureCallback berjalan asinkron. Cocokkan timestamp sensor,
                // jangan memasangkan metadata dari frame berbeda hanya berdasarkan urutan antrean.
                val deadline = SystemClock.elapsedRealtime() + TimeUnit.SECONDS.toMillis(wait.coerceAtLeast(1))
                var image: Image? = null
                var result: TotalCaptureResult? = null
                while (!closed && SystemClock.elapsedRealtime() < deadline) {
                    if (image == null) image = images.poll(200, TimeUnit.MILLISECONDS)
                    if (result == null) result = results.poll(200, TimeUnit.MILLISECONDS)
                    val currentImage = image
                    val currentResult = result
                    if (currentImage != null && currentResult != null) {
                        val resultTimestamp = currentResult.get(CaptureResult.SENSOR_TIMESTAMP)
                        if (resultTimestamp != null && resultTimestamp == currentImage.timestamp) {
                            return currentImage to currentResult
                        }
                        if (resultTimestamp == null || currentImage.timestamp < resultTimestamp) {
                            currentImage.close()
                            image = null
                        } else {
                            result = null
                        }
                    }
                }
                image?.close()
                return null
            }

            var direct: Pair<Image, TotalCaptureResult>? = null
            if (force && manual && total > 1) {
                val ns = (seconds * 1e9).toLong()
                try {
                    val long = device!!.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(reader!!.surface)
                        apply(ns, iso, focus, false)
                    }.build()
                    direct = shot(long, (seconds * 3 + 10).toLong())
                } catch (_: Exception) {}
                // Simpan satu eksposur hanya jika sensor benar-benar melaporkan durasi yang diminta.
                val actual = direct?.second?.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
                if (actual >= ns * 9 / 10) total = 1
                else {
                    direct?.first?.close()
                    direct = null
                    s.abortCaptures()
                    Thread.sleep(500)
                    while (true) (images.poll() ?: break).close()
                }
            }
            for (n in 1..total) {
                val (image, result) = direct ?: shot(request, (maxExposure * 2 + 10).toLong()) ?: return "Gagal: frame $n tidak diterima"
                image.use {
                    w = it.width
                    h = it.height
                    val pixelCount = w.toLong() * h.toLong()
                    val bytesPerPixelBudget = if (raw) 8L else 20L
                    val memoryBudget = Runtime.getRuntime().maxMemory() * 6L / 10L
                    require(pixelCount > 0L && pixelCount * bytesPerPixelBudget <= memoryBudget) {
                        "Resolusi frame melampaui batas memori aman"
                    }
                    require(pixelCount <= Int.MAX_VALUE.toLong() / if (raw) 1L else 3L) {
                        "Dimensi frame terlalu besar untuk diproses"
                    }
                    val plane = it.planes[0]
                    if (raw) {
                        val acc = sum ?: IntArray(w * h).also { a -> sum = a }
                        val data = plane.buffer.duplicate().order(ByteOrder.nativeOrder())
                        val base = data.position()
                        val rowStride = plane.rowStride
                        val pixelStride = plane.pixelStride
                        fun px(x: Int, y: Int): Int {
                            val offset = base + y * rowStride + x * pixelStride
                            require(offset >= base && offset + 1 < data.limit()) { "Buffer RAW tidak lengkap" }
                            return data.getShort(offset).toInt() and 0xffff
                        }
                        if (align) { if (n == 1) stars = findStars(w, h, ::px) else track(w, h, ::px) }
                        for (y in 0 until h) {
                            val sy = if (y + dy in 0 until h) y + dy else y
                            for (x in 0 until w) acc[y * w + x] += px(if (x + dx in 0 until w) x + dx else x, sy)
                        }
                    } else {
                        val bytes = ByteArray(plane.buffer.remaining()).also { b -> plane.buffer.get(b) }
                        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                            ?: throw IllegalStateException("Frame JPEG tidak dapat didekode")
                        require(bitmap.width == w && bitmap.height == h) {
                            "Dimensi JPEG berubah di tengah stacking"
                        }
                        val acc = sum ?: IntArray(Math.multiplyExact(w * h, 3)).also { a -> sum = a }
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
            val saved = if (raw) saveDng(sum!!, w, h, total, brighten, last!!) else saveJpeg(sum!!, w, h, total, brighten)
            val sensor = (last!!.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L) / 1e9
            return saved + " %.1f MP".format(w * h / 1e6) + (if (total == 1) " (1 eksposur" else " (stacking $total") + ", SENSOR ${"%.2f".format(sensor)}s)"
        } catch (e: Throwable) {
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

    private fun track(w: Int, h: Int, px: (Int, Int) -> Int) {
        if (stars.size < 10) return
        var best = -1L
        var bx = dx
        var by = dy
        for (oy in dy - 8..dy + 8 step 2) for (ox in dx - 8..dx + 8 step 2) {
            var score = 0L
            for ((x, y) in stars) if (x + ox in 0 until w - 1 && y + oy in 0 until h - 1) score += block(x + ox, y + oy, px)
            if (score > best) { best = score; bx = ox; by = oy }
        }
        dx = bx
        dy = by
    }

    private fun saveDng(sum: IntArray, w: Int, h: Int, n: Int, brighten: Boolean, result: TotalCaptureResult): String {
        val black = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)!!
        val white = chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)!!
        val byteCount = Math.multiplyExact(Math.multiplyExact(w, h), 2)
        val out = ByteBuffer.allocateDirect(byteCount).order(ByteOrder.nativeOrder())
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            val b = black.getOffsetForIndex(x % 2, y % 2)
            val v = if (brighten) sum[i] - b * (n - 1) else sum[i] / n
            out.putShort(i * 2, v.coerceIn(0, white).toShort())
        }
        val rotation = when (chars.get(CameraCharacteristics.SENSOR_ORIENTATION)) {
            90 -> ExifInterface.ORIENTATION_ROTATE_90
            180 -> ExifInterface.ORIENTATION_ROTATE_180
            270 -> ExifInterface.ORIENTATION_ROTATE_270
            else -> ExifInterface.ORIENTATION_NORMAL
        }
        val small = makeRawThumbnail(w, h, out, black, white)
        val saved = save("dng", "image/x-adobe-dng") { stream ->
            DngCreator(chars, result).use { it.setOrientation(rotation); it.writeByteBuffer(stream, Size(w, h), out, 0) }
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


    private fun makeRawThumbnail(w: Int, h: Int, data: ByteBuffer, black: android.hardware.camera2.params.BlackLevelPattern, white: Int): Bitmap {
        val step = maxOf(2, (w / 640 / 2) * 2)
        val outW = (w / step).coerceAtLeast(1)
        val outH = (h / step).coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        fun sample(x: Int, y: Int): Int {
            val rawValue = data.getShort((y * w + x) * 2).toInt() and 0xffff
            val blackLevel = black.getOffsetForIndex(x and 1, y and 1)
            val range = (white - blackLevel).coerceAtLeast(1)
            val linear = ((rawValue - blackLevel).toDouble() / range).coerceIn(0.0, 1.0)
            return (Math.pow(linear, 1.0 / 2.2) * 255.0).toInt()
        }
        for (j in 0 until outH) for (i in 0 until outW) {
            val x = (i * step).coerceAtMost(w - 2)
            val y = (j * step).coerceAtMost(h - 2)
            bitmap.setPixel(i, j, Color.rgb(sample(x, y), (sample(x + 1, y) + sample(x, y + 1)) / 2, sample(x + 1, y + 1)))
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

    private fun save(ext: String, mime: String, write: (OutputStream) -> Unit): String {
        val name = "Nyx_${System.currentTimeMillis()}.$ext"
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/NyxCamera")
            }
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore tidak dapat membuat file")
            try {
                val output = context.contentResolver.openOutputStream(uri)
                    ?: throw IllegalStateException("Output penyimpanan tidak tersedia")
                output.use(write)
                lastSavedUri = uri
            } catch (error: Throwable) {
                try { context.contentResolver.delete(uri, null, null) } catch (_: Exception) {}
                throw error
            }
        } else {
            val dir = context.getExternalFilesDir(Environment.DIRECTORY_PICTURES)
                ?: context.filesDir
            if (!dir.exists() && !dir.mkdirs()) throw IllegalStateException("Folder penyimpanan tidak dapat dibuat")
            val file = File(dir, name)
            try {
                file.outputStream().use(write)
                lastSavedUri = Uri.fromFile(file)
            } catch (error: Throwable) {
                try { file.delete() } catch (_: Exception) {}
                throw error
            }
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
        try { oldReader?.close() } catch (_: Exception) {}
        try { oldPreview?.release() } catch (_: Exception) {}
        thread.quitSafely()
    }
}