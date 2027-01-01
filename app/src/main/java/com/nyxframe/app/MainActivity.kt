package com.nyxframe.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.TextureView
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.zIndex
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.nyxframe.app.camera.CameraController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    private var granted by mutableStateOf(false)
    private val ask = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        granted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (!granted) ask.launch(Manifest.permission.CAMERA)
        val colors = darkColorScheme(primary = Color(0xFFFFC627), onPrimary = Color.Black, secondaryContainer = Color(0xFF3A3010))
        setContent {
            MaterialTheme(colorScheme = colors) {
                if (granted) CameraScreen()
                else Button(onClick = { ask.launch(Manifest.permission.CAMERA) }) { Text("Izinkan kamera") }
            }
        }
    }
}

private val speeds = (listOf(1 / 30.0, 1 / 15.0, 1 / 8.0, 0.25, 0.5, 2.5) + (1..30).map { it.toDouble() } + 45.0 + 50.0 + 55.0 + 60.0).sorted()
private fun label(s: Double) = if (s < 1) "1/${(1 / s).roundToInt()}" else if (s == 2.5) "2.5s" else "${s.toInt()}s"

@Composable
private fun CameraScreen() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val lifecycleOwner = context as LifecycleOwner
    val prefs = remember { context.getSharedPreferences("nyxframe_camera_settings", android.content.Context.MODE_PRIVATE) }

    var generation by remember { mutableIntStateOf(0) }
    var camera by remember { mutableStateOf<CameraController?>(null) }
    var activeSurface by remember { mutableStateOf<SurfaceTexture?>(null) }
    var status by remember { mutableStateOf("Menyiapkan…") }
    var speed by remember { mutableIntStateOf(prefs.getInt("speed_index", 6).coerceIn(0, speeds.lastIndex)) }
    var iso by remember { mutableFloatStateOf(prefs.getFloat("iso", 800f)) }
    var focus by remember { mutableFloatStateOf(prefs.getFloat("focus", 0f)) }
    var tab by remember { mutableStateOf(prefs.getString("tab", "SPEED") ?: "SPEED") }
    var brighten by remember { mutableStateOf(prefs.getBoolean("brighten", true)) }
    var lens by remember { mutableIntStateOf(prefs.getInt("lens", 0).coerceAtLeast(0)) }
    val holding = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    var timed by remember { mutableStateOf(false) }
    var burstCounter by remember { mutableStateOf("") }
    var burstPanel by remember { mutableStateOf(false) }
    var running by remember { mutableStateOf(false) }
    val counts = listOf(10, 20, 30, 50, 100, 200, 300, 400, 500, 600, 0) // 0 = tanpa batas
    var countIndex by remember { mutableIntStateOf(0) }
    var interval by remember { mutableIntStateOf(1) }
    var wb by remember { mutableIntStateOf(prefs.getInt("white_balance", 5500).coerceIn(2300, 10000)) }
    val ring = remember { Animatable(0f) }
    var align by remember { mutableStateOf(prefs.getBoolean("star_alignment", true)) }
    var grid by remember { mutableStateOf(prefs.getBoolean("grid", true)) }
    var texture by remember { mutableStateOf<TextureView?>(null) }
    var lastPhoto by remember { mutableStateOf<Bitmap?>(null) }
    var lastPhotoUri by remember { mutableStateOf(prefs.getString("last_saved_uri", null)?.let(Uri::parse)) }
    var histogram by remember { mutableStateOf(IntArray(32)) }
    var timer by remember { mutableIntStateOf(prefs.getInt("timer_seconds", 2).let { if (it in listOf(0, 2, 5, 10)) it else 2 }) }
    var settings by remember { mutableStateOf(false) }
    var showHistogram by remember { mutableStateOf(prefs.getBoolean("histogram", true)) }
    var starAssist by remember { mutableStateOf(prefs.getBoolean("star_focus_assist", false)) }
    var starPoints by remember { mutableStateOf(emptyList<Pair<Float, Float>>()) }
    var focusSharpness by remember { mutableIntStateOf(0) }
    var red by remember { mutableStateOf(prefs.getBoolean("night_mode", false)) }
    var busy by remember { mutableStateOf(false) }

    val scope = rememberCoroutineScope()
    // Perbarui layar setelah penyimpanan di latar belakang selesai.
    SideEffect {
        val saving = camera
        if (saving != null) {
        saving.onSaved = { message ->
            Handler(Looper.getMainLooper()).post {
                if (!busy) status = message
                saving.lastSavedUri?.let { uri ->
                    lastPhotoUri = uri
                    prefs.edit().putString("last_saved_uri", uri.toString()).apply()
                }
                saving.thumbnail?.let { source ->
                    val small = source.copy(Bitmap.Config.ARGB_8888, false)
                    lastPhoto = small
                    scope.launch(Dispatchers.IO) {
                        java.io.File(context.filesDir, "last_photo_preview.jpg").outputStream().use {
                            small.compress(Bitmap.CompressFormat.JPEG, 88, it)
                        }
                    }
                }
            }
        }
        }
    }
    val accent = if (red) Color(0xFFFF3B30) else Color(0xFFFFC627)
    val textColor = if (red) Color(0xFFB0261E) else Color(0xFFEDEAE3)
    val panel = Color(0xFF12141B)

    LaunchedEffect(speed, iso, focus, tab, brighten, lens, wb, align, grid, timer, red, showHistogram) {
        prefs.edit()
            .putInt("speed_index", speed).putFloat("iso", iso).putFloat("focus", focus)
            .putString("tab", tab).putBoolean("brighten", brighten).putInt("lens", lens)
            .putInt("white_balance", wb).putBoolean("star_alignment", align)
            .putBoolean("grid", grid).putInt("timer_seconds", timer)
            .putBoolean("night_mode", red).putBoolean("histogram", showHistogram)
            .putBoolean("star_focus_assist", starAssist).apply()
    }

    LaunchedEffect(Unit) {
        val restored = withContext(Dispatchers.IO) {
            BitmapFactory.decodeFile(java.io.File(context.filesDir, "last_photo_preview.jpg").absolutePath)
        }
        if (restored != null) lastPhoto = restored
    }

    LaunchedEffect(texture, starAssist) {
        while (true) {
            texture?.takeIf { it.isAvailable }?.getBitmap(160, 120)?.let { bitmap ->
                val bins = IntArray(32)
                val lum = IntArray(160 * 120)
                var total = 0L
                var totalSq = 0L
                for (y in 0 until 120) for (x in 0 until 160) {
                    val color = bitmap.getPixel(x, y)
                    val value = (android.graphics.Color.red(color) * 3 +
                        android.graphics.Color.green(color) * 6 +
                        android.graphics.Color.blue(color)) / 10
                    lum[y * 160 + x] = value
                    total += value
                    totalSq += value.toLong() * value
                    val bin = (value / 8).coerceIn(0, 31)
                    bins[bin]++
                }
                if (starAssist) {
                    var edge = 0L
                    var samples = 0
                    for (y in 1 until 119 step 2) for (x in 1 until 159 step 2) {
                        val i = y * 160 + x
                        edge += kotlin.math.abs(4 * lum[i] - lum[i - 1] - lum[i + 1] - lum[i - 160] - lum[i + 160])
                        samples++
                    }
                    focusSharpness = (edge / samples).toInt()
                    val mean = total.toDouble() / lum.size
                    val variance = (totalSq.toDouble() / lum.size - mean * mean).coerceAtLeast(0.0)
                    val threshold = (mean + kotlin.math.sqrt(variance) * 2.2).coerceAtLeast(18.0)
                    val points = ArrayList<Pair<Float, Float>>()
                    for (y in 2 until 118 step 2) for (x in 2 until 158 step 2) {
                        val v = lum[y * 160 + x]
                        if (v < threshold) continue
                        var peak = true
                        for (oy in -1..1) for (ox in -1..1) {
                            if (ox != 0 || oy != 0) if (lum[(y + oy) * 160 + x + ox] > v) peak = false
                        }
                        if (peak) points.add(x / 160f to y / 120f)
                    }
                    starPoints = points.take(36)
                } else {
                    starPoints = emptyList()
                    focusSharpness = 0
                }
                bitmap.recycle()
                histogram = bins
            }
            delay(if (starAssist) 250 else 500)
        }
    }

    LaunchedEffect(status, speed, iso, focus, busy, wb) {
        camera?.kelvin = wb
        if (!busy) camera?.updatePreview(speeds[speed], iso.toInt(), focus)
    }

    val openCamera: (SurfaceTexture) -> Unit = { surface ->
        // Mencegah dua sesi kamera dibuka untuk SurfaceTexture yang sama.
        if (activeSurface !== surface || camera == null) {
            camera?.close()
            camera = null
            activeSurface = surface
            status = "Menghubungkan kamera…"
            try {
                val fresh = CameraController(context, lens)
                camera = fresh
                fresh.open(surface) { message ->
                    Handler(Looper.getMainLooper()).post {
                        if (camera === fresh) status = message
                    }
                }
            } catch (error: Exception) {
                activeSurface = null
                status = "Kamera gagal: ${error.message ?: error.javaClass.simpleName}"
            }
        }
    }
    val latestOpenCamera by rememberUpdatedState(openCamera)

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> {
                    camera?.close()
                    camera = null
                    activeSurface = null
                    status = "Kamera dijeda"
                }
                Lifecycle.Event.ON_RESUME -> {
                    texture?.takeIf { it.isAvailable }?.surfaceTexture?.let { latestOpenCamera(it) }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            camera?.close()
            camera = null
            activeSurface = null
            lastPhoto?.recycle()
            lastPhoto = null
        }
    }

    @Composable
    fun chip(title: String, value: String, active: Boolean, onClick: () -> Unit) {
        Column(
            Modifier.clickable(enabled = !busy, onClick = onClick).padding(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(title, color = if (active) accent else textColor, fontSize = 11.sp)
            Text(value, color = if (active) accent else textColor, fontSize = 15.sp)
        }
    }

    Column(Modifier.fillMaxSize().background(Color.Black).systemBarsPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            chip("SETELAN", "⚙", settings) { settings = true }
            chip("TIMER", if (timer == 0) "OFF" else "${timer}s", timer > 0) {
                timer = when (timer) { 0 -> 2; 2 -> 5; 5 -> 10; else -> 0 }
            }
            chip("FORMAT", if (camera?.raw == false) "JPEG" else "RAW", false) { }
            chip("BURST", if (timed) "${if (counts[countIndex] == 0) "∞" else counts[countIndex]} • ${interval}s" else "OFF", timed) {
                                burstPanel = true
            }
        }

        if (burstPanel) Dialog(onDismissRequest = { burstPanel = false }) {
            Column(Modifier.fillMaxWidth().background(panel, RoundedCornerShape(24.dp)).padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Burst berwaktu", color = textColor, fontSize = 18.sp)
                                Text("Jumlah foto", color = textColor, fontSize = 12.sp)
                Ruler(counts.map { if (it == 0) "∞" else "$it" }, countIndex, true, accent, textColor) { countIndex = it }
                Text("Jeda antar foto (detik)", color = textColor, fontSize = 12.sp)
                Ruler((1..60).map { "$it" }, interval - 1, true, accent, textColor) { interval = it + 1 }
                Spacer(Modifier.height(12.dp))
                Button(onClick = { timed = true; burstPanel = false }, modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color.Black)) {
                    Text("AKTIFKAN BURST")
                }
                OutlinedButton(onClick = { timed = false; burstPanel = false }, modifier = Modifier.fillMaxWidth()) {
                    Text("MATIKAN BURST", color = textColor)
                }
            }
        }
        if (settings) Dialog(
            onDismissRequest = { settings = false },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Column(
                Modifier.fillMaxSize().background(Color.Black).systemBarsPadding()
                    .verticalScroll(rememberScrollState()).padding(20.dp)
            ) {
                Text("‹  Pengaturan", color = textColor, fontSize = 22.sp,
                    modifier = Modifier.fillMaxWidth().clickable { settings = false }.padding(vertical = 8.dp))

                @Composable fun section(title: String) {
                    Text(title, color = accent, fontSize = 13.sp, modifier = Modifier.padding(top = 24.dp, bottom = 4.dp))
                }
                @Composable fun item(title: String, note: String, value: String, onClick: () -> Unit) {
                    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).padding(end = 12.dp)) {
                            Text(title, color = textColor, fontSize = 16.sp)
                            Text(note, color = textColor.copy(alpha = 0.55f), fontSize = 12.sp)
                        }
                        Text(value, color = accent, fontSize = 14.sp)
                    }
                }
                fun onOff(value: Boolean) = if (value) "AKTIF" else "MATI"

                section("PEMOTRETAN")
                item("Timer", "Jeda sebelum memotret, mencegah guncangan", if (timer == 0) "OFF" else "$timer detik") {
                    timer = when (timer) { 0 -> 2; 2 -> 5; 5 -> 10; else -> 0 }
                }
                item("Mode stacking", "Terang menjumlahkan cahaya, Bersih mengurangi noise", if (brighten) "TERANG" else "BERSIH") { brighten = !brighten }
                camera?.takeIf { it.raw && it.manual }?.let { current ->
                    item("Kalibrasi dark frame", "Tutup lensa sepenuhnya; gunakan ISO dan shutter yang sama", "AMBIL") {
                        if (!busy) {
                            busy = true
                            scope.launch {
                                status = "Tutup lensa sepenuhnya • mengambil dark frame"
                                val message = withContext(Dispatchers.IO) {
                                    current.captureDarkFrame(speeds[speed], iso.toInt(), focus)
                                }
                                status = message
                                busy = false
                            }
                        }
                    }
                }
                item("Kunci bintang", "Menyelaraskan bintang antar-frame (khusus RAW)", onOff(align)) { align = !align }

                section("TAMPILAN")
                item("Grid 3×3", "Garis bantu komposisi", onOff(grid)) { grid = !grid }
                item("Histogram", "Sebaran terang gelap dari live view", onOff(showHistogram)) { showHistogram = !showHistogram }
                item("Bantuan fokus bintang", "Tandai titik cahaya dan ukur ketajaman live view", onOff(starAssist)) { starAssist = !starAssist }
                item("Mode malam", "Warna merah agar mata tetap beradaptasi gelap", onOff(red)) { red = !red }

                section("KAMERA")
                camera?.let { current ->
                    if (current.lenses > 1) item("Lensa", "Ketuk untuk ganti kamera belakang", "${lens + 1} dari ${current.lenses}") {
                        texture?.surfaceTexture?.let { surface ->
                            val nextLens = (lens + 1) % current.lenses
                            camera?.close()
                            camera = null
                            activeSurface = null
                            lens = nextLens
                            status = "Menyiapkan…"
                            openCamera(surface)
                        }
                    }
                    item("Info perangkat", "RAW: ${if (current.raw) "ya" else "tidak"} • Manual: ${if (current.manual) "ya" else "tidak"} • ISO ${current.minIso}–${current.maxIso} • Shutter maks ${"%.2f".format(current.maxExposure)}s", "") { }
                }
            }
        }

        Box(Modifier.weight(1f).padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
            Box(Modifier.aspectRatio(3f / 4f).clip(RoundedCornerShape(20.dp))) {
                key(generation) {
                    AndroidView(modifier = Modifier.fillMaxSize(), factory = { viewContext ->
                        TextureView(viewContext).apply {
                            texture = this
                            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                                    latestOpenCamera(surface)
                                }
                                override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit
                                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                                    if (activeSurface === surface) {
                                        camera?.close()
                                        camera = null
                                        activeSurface = null
                                    }
                                    texture = null
                                    status = "Menyiapkan…"
                                    generation++
                                    return true
                                }
                                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
                            }
                        }
                    })
                }
                Canvas(Modifier.fillMaxSize()) {
                    if (grid) for (i in 1..2) {
                        val lineColor = textColor.copy(alpha = 0.25f)
                        drawLine(lineColor, Offset(size.width * i / 3, 0f), Offset(size.width * i / 3, size.height))
                        drawLine(lineColor, Offset(0f, size.height * i / 3), Offset(size.width, size.height * i / 3))
                    }
                    if (starAssist) starPoints.forEach { (x, y) ->
                        val point = Offset(size.width * x, size.height * y)
                        drawCircle(accent, radius = 5.dp.toPx(), center = point)
                        drawCircle(Color.White.copy(alpha = 0.9f), radius = 8.dp.toPx(), center = point, style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.dp.toPx()))
                    }
                }
                if (starAssist) Text(
                    "STAR FOCUS  •  KETAJAMAN $focusSharpness",
                    color = accent, fontSize = 10.sp,
                    modifier = Modifier.align(Alignment.BottomCenter).padding(10.dp)
                        .background(Color(0xCC000000), RoundedCornerShape(8.dp)).padding(horizontal = 10.dp, vertical = 5.dp)
                )
                if (running) Text(burstCounter, color = accent, fontSize = 30.sp,
            modifier = Modifier.align(Alignment.TopStart).padding(12.dp).background(Color(0x99000000), RoundedCornerShape(12.dp)).padding(horizontal = 12.dp, vertical = 4.dp))
        if (showHistogram) Canvas(Modifier.align(Alignment.TopEnd).padding(12.dp).size(96.dp, 40.dp).background(Color(0x88000000))) {
                    val maximum = histogram.max().coerceAtLeast(1)
                    val barWidth = size.width / 32
                    histogram.forEachIndexed { index, value ->
                        val barHeight = size.height * value / maximum
                        drawRect(accent, Offset(index * barWidth, size.height - barHeight), Size(barWidth, barHeight))
                    }
                }
            }
        }

        Column(
            Modifier.fillMaxWidth().background(panel, RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(status, color = accent, fontSize = 12.sp, letterSpacing = 1.sp)
            camera?.let { current ->
                val isos = (listOf(50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250, 1600, 2000, 2500, 3200, 4000, 5000, 6400, 8000, 10000, 12800)
                    .filter { it in current.minIso..current.maxIso } + current.minIso + current.maxIso +
                    (if (current.raw) listOf(current.maxIso * 2, current.maxIso * 4) else emptyList())).distinct().sorted()

                if (tab == "SPEED" && current.manual) Ruler(speeds.map(::label), speed, !busy, accent, textColor) { speed = it }
                if (tab == "ISO" && current.manual) Ruler(isos.map { "$it" }, isos.indices.minBy { kotlin.math.abs(isos[it] - iso) }, !busy, accent, textColor) { iso = isos[it].toFloat() }
                if (tab == "WB") Ruler((23..100).map { "${it * 100}" }, wb / 100 - 23, !busy, accent, textColor) { wb = (it + 23) * 100 }
                if (tab == "FOCUS" && current.minFocus > 0f) Ruler(List(41) { if (it == 0) "∞" else "%.2f".format(current.minFocus * it / 40) }, (focus / current.minFocus * 40).roundToInt(), !busy, accent, textColor) { focus = current.minFocus * it / 40 }
                if (tab == "FOCUS" && starAssist) Text("Arahkan ke bintang terang; titik bertanda membantu menemukan bintang. Geser fokus sampai nilai ketajaman mencapai puncak.", color = textColor.copy(alpha = 0.8f), fontSize = 11.sp)

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    chip("WB", if (current.exactKelvin) "$wb" else "≈$wb", tab == "WB") { tab = "WB" }
                    chip("SPEED", if (current.manual) label(speeds[speed]) else "AUTO", tab == "SPEED") { tab = "SPEED" }
                    chip("ISO", if (current.manual) "${iso.toInt()}" else "AUTO", tab == "ISO") { tab = "ISO" }
                    chip("FOCUS", if (current.minFocus == 0f) "TETAP" else if (focus == 0f) "∞" else "%.1f".format(focus), tab == "FOCUS") { tab = "FOCUS" }
                }

                val count = current.frames(speeds[speed])
                Text(
                    (if (!current.manual) "AUTO • $count frame" else if (count == 1) "EKSPOSUR MURNI • 1 frame" else "STACKING • $count frame") +
                        " • maks sensor ${"%.2f".format(current.maxExposure)}s",
                    color = textColor, fontSize = 11.sp
                )

                val shoot by rememberUpdatedState<() -> Unit>({
                    if (!busy && status != "Menyiapkan…") {
                                    busy = true
                                    current.align = align
                                    scope.launch {
                                        try {
                                            for (seconds in timer downTo 1) {
                                                status = "Timer $seconds"
                                                delay(1000)
                                            }
                                            val exposureMs = (speeds[speed] * 1000).toInt().coerceAtLeast(1)
                                            val spin = launch {
                                                ring.snapTo(0f)
                                                ring.animateTo(1f, tween(exposureMs, easing = LinearEasing))
                                            }
                                            status = withContext(Dispatchers.IO) {
                                                current.capture(speeds[speed], iso.toInt(), focus, brighten) { frame, total ->
                                                    Handler(Looper.getMainLooper()).post {
                                                        status = "Frame $frame/$total, jangan gerakkan HP"
                                                    }
                                                }
                                            }
                                            spin.cancel()
                                            ring.snapTo(0f)
                                            current.lastSavedUri?.let { uri ->
                                                lastPhotoUri = uri
                                                prefs.edit().putString("last_saved_uri", uri.toString()).apply()
                                            }
                                            current.thumbnail?.let { source ->
                                                val preview = source.copy(Bitmap.Config.ARGB_8888, false)
                                                withContext(Dispatchers.IO) {
                                                    java.io.File(context.filesDir, "last_photo_preview.jpg").outputStream().use { output ->
                                                        preview.compress(Bitmap.CompressFormat.JPEG, 88, output)
                                                    }
                                                }
                                                val old = lastPhoto
                                                lastPhoto = preview
                                                if (old !== preview && old?.isRecycled == false) old.recycle()
                                            }
                                        } catch (error: Exception) {
                                            status = "Gagal memotret: ${error.message ?: "coba lagi"}"
                                        } finally {
                                            ring.snapTo(0f)
                                            busy = false
                                        }
                                    }
                                }
                })
                // Burst berwaktu: tiap foto memakai pengaturan Pro yang sedang dipilih.
                val startBurst by rememberUpdatedState<() -> Unit>({
                    if (!busy && status != "Menyiapkan…") {
                        busy = true
                        running = true
                        holding.set(true)
                        current.align = align
                        val total = counts[countIndex]
                        scope.launch {
                            try {
                                for (seconds in timer downTo 1) {
                                    if (!holding.get()) break
                                    status = "Timer $seconds"
                                    delay(1000)
                                }
                                var done = 0
                                while (holding.get() && camera === current && (total == 0 || done < total)) {
                                    val start = System.currentTimeMillis()
                                    status = "Foto ${done + 1}/${if (total == 0) "∞" else "$total"} • ketuk rana untuk berhenti"
                                    val label = status
                                    burstCounter = "$done/${if (total == 0) "∞" else "$total"}"
                                    val spin = launch {
                                        ring.snapTo(0f)
                                        ring.animateTo(1f, tween((speeds[speed] * 1000).toInt().coerceAtLeast(300), easing = LinearEasing))
                                    }
                                    val result = withContext(Dispatchers.IO) {
                                        if (current.canSnap(speeds[speed]) && iso <= current.maxIso) current.snap(speeds[speed], iso.toInt(), focus)
                                        else current.capture(speeds[speed], iso.toInt(), focus, brighten) { frame, frames ->
                                            Handler(Looper.getMainLooper()).post { if (running) status = "$label • frame $frame/$frames" }
                                        }
                                    }
                                    // Selesaikan satu putaran penuh sebelum lanjut.
                                    if (result.startsWith("Gagal")) spin.cancel() else spin.join()
                                    if (result.startsWith("Gagal")) { status = "$result (setelah $done foto)"; return@launch }
                                    done++
                                    burstCounter = "$done/${if (total == 0) "∞" else "$total"}"
                                    current.lastSavedUri?.let { lastPhotoUri = it; prefs.edit().putString("last_saved_uri", it.toString()).apply() }
                                    current.thumbnail?.let { lastPhoto = it.copy(Bitmap.Config.ARGB_8888, false) }
                                    // Jeda dihitung dari awal foto sebelumnya.
                                    while (holding.get() && (total == 0 || done < total) && System.currentTimeMillis() - start < interval * 1000L) delay(100)
                                }
                                ring.snapTo(0f)
                                status = "Burst selesai: $done foto"
                            } finally {
                                running = false
                                busy = false
                            }
                        }
                    }
                })

                // Rana selalu tepat di tengah layar; thumbnail ditumpangkan di sebelah kanannya.
                Box(
                    Modifier.fillMaxWidth().height(94.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        Modifier.size(90.dp).align(Alignment.Center),
                        contentAlignment = Alignment.Center
                    ) {
                        // Saat burst, kotak di tengah menandakan ketuk untuk berhenti.
                        if (running) Box(Modifier.size(22.dp).background(Color.Black, RoundedCornerShape(4.dp)).zIndex(1f))
                        // Waktu eksposur habis tetapi foto masih diproses: tampilkan putaran loading.
                        if (busy && ring.value >= 1f) CircularProgressIndicator(Modifier.fillMaxSize(), color = accent, strokeWidth = 5.dp)
                        Canvas(Modifier.fillMaxSize()) {
                            if (ring.value < 1f) drawArc(accent, -90f, 360f * ring.value, false,
                                style = androidx.compose.ui.graphics.drawscope.Stroke(5.dp.toPx()))
                        }
                        Box(
                            Modifier.size(72.dp).border(4.dp, textColor, CircleShape).padding(8.dp)
                                .background(if (busy) Color.Gray else accent, CircleShape)
                                .pointerInput(Unit) {
                                    detectTapGestures(
                                                                                onTap = { if (running) holding.set(false) else if (timed) startBurst() else shoot() }
                                    )
                                }
                        )
                    }

                    lastPhoto?.let { photo ->
                    Box(
                        Modifier.align(Alignment.CenterStart).padding(start = 20.dp)
                            .size(56.dp)
                            .border(
                                if (lastPhoto != null) 2.dp else 0.dp,
                                if (lastPhoto != null) accent else Color.Transparent,
                                CircleShape
                            )
                            .clip(CircleShape)
                            .background(Color(0xCC12141B))
                    ) {
                            Image(
                                bitmap = photo.asImageBitmap(),
                                contentDescription = "Buka foto terakhir di Galeri",
                                modifier = Modifier.fillMaxSize()
                                    .clickable(enabled = lastPhotoUri != null && !busy) {
                                        val uri = lastPhotoUri
                                        if (uri != null) {
                                            try {
                                                val mime = context.contentResolver.getType(uri) ?: "image/*"
                                                val viewIntent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
                                                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                                context.startActivity(Intent.createChooser(viewIntent, "Buka foto dengan"))
                                            } catch (_: Exception) {
                                                status = "Foto tidak dapat dibuka"
                                            }
                                        }
                                    },
                                contentScale = ContentScale.Crop
                            )
                    }
                    }
                }
            }
        }
    }
}

@Composable
private fun Ruler(labels: List<String>, index: Int, enabled: Boolean, accent: Color, text: Color, onIndex: (Int) -> Unit) {
    val current by rememberUpdatedState(index)
    val change by rememberUpdatedState(onIndex)
    var drag by remember { mutableFloatStateOf(0f) }
    val step = with(androidx.compose.ui.platform.LocalDensity.current) { 14.dp.toPx() }
    val state = rememberDraggableState { delta ->
        drag -= delta
        val moved = (drag / step).toInt()
        if (moved != 0) {
            drag -= moved * step
            change((current + moved).coerceIn(0, labels.lastIndex))
        }
    }
    Column(Modifier.fillMaxWidth().draggable(state, Orientation.Horizontal, enabled), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            Text(labels.getOrElse(index - 5) { "" }, color = text.copy(alpha = 0.6f), fontSize = 13.sp)
            Text(labels[index.coerceIn(labels.indices)], color = accent, fontSize = 17.sp)
            Text(labels.getOrElse(index + 5) { "" }, color = text.copy(alpha = 0.6f), fontSize = 13.sp)
        }
        Canvas(Modifier.fillMaxWidth().height(40.dp)) {
            val middle = size.width / 2
            for (i in labels.indices) {
                val x = middle + (i - index) * step
                if (i != index && x in 0f..size.width) {
                    val fade = 1f - 0.8f * kotlin.math.abs(x - middle) / middle
                    drawLine(text.copy(alpha = fade), Offset(x, size.height * 0.25f), Offset(x, size.height * 0.8f), 2.dp.toPx())
                }
            }
            drawLine(accent, Offset(middle, 0f), Offset(middle, size.height), 3.dp.toPx())
        }
    }
}
