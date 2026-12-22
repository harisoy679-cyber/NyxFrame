package com.nyxframe.app

import android.Manifest
import android.content.pm.PackageManager
import android.content.Intent
import android.net.Uri
import android.graphics.SurfaceTexture
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.TextureView
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.nyxframe.app.camera.CameraController
import kotlinx.coroutines.*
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
        setContent { MaterialTheme(colorScheme = colors) { if (granted) CameraScreen() else Button({ ask.launch(Manifest.permission.CAMERA) }) { Text("Izinkan kamera") } } }
    }
}

private val speeds = listOf(1 / 30.0, 1 / 15.0, 1 / 8.0, 0.25, 0.5) + (1..30).map { it.toDouble() } + 45.0
private fun label(s: Double) = if (s < 1) "1/${(1 / s).roundToInt()}" else "${s.toInt()}s"

@Composable
private fun CameraScreen() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val lifecycleOwner = context as androidx.lifecycle.LifecycleOwner
    // Preferensi kamera disimpan lokal dan dipulihkan setiap aplikasi dibuka.
    val prefs = remember {
        context.getSharedPreferences("nyxframe_camera_settings", android.content.Context.MODE_PRIVATE)
    }
    var generation by remember { mutableIntStateOf(0) }
    var camera by remember { mutableStateOf<CameraController?>(null) }
    var status by remember { mutableStateOf("Menyiapkan…") }
    var speed by remember { mutableIntStateOf(prefs.getInt("speed_index", 6).coerceIn(0, speeds.lastIndex)) }
    var iso by remember { mutableFloatStateOf(prefs.getFloat("iso", 800f)) }
    var focus by remember { mutableFloatStateOf(prefs.getFloat("focus", 0f)) }
    var tab by remember { mutableStateOf(prefs.getString("tab", "SPEED") ?: "SPEED") }
    var brighten by remember { mutableStateOf(prefs.getBoolean("brighten", true)) }
    var lens by remember { mutableIntStateOf(prefs.getInt("lens", 0).coerceAtLeast(0)) }
    var wb by remember { mutableIntStateOf(prefs.getInt("white_balance", 5500).coerceIn(2300, 10000)) }
    val ring = remember { androidx.compose.animation.core.Animatable(0f) }
    var align by remember { mutableStateOf(prefs.getBoolean("star_alignment", true)) }
    var grid by remember { mutableStateOf(prefs.getBoolean("grid", true)) }
    var texture by remember { mutableStateOf<TextureView?>(null) }
    var lastPhoto by remember { mutableStateOf<Bitmap?>(null) }
    var lastPhotoUri by remember { mutableStateOf(prefs.getString("last_saved_uri", null)?.let { Uri.parse(it) }) }
    var histogram by remember { mutableStateOf(IntArray(32)) }
    var timer by remember { mutableIntStateOf(prefs.getInt("timer_seconds", 2).let { if (it in listOf(0, 2, 5, 10)) it else 2 }) }
    var menu by remember { mutableStateOf("") }
    var red by remember { mutableStateOf(prefs.getBoolean("night_mode", false)) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val accent = if (red) Color(0xFFFF3B30) else Color(0xFFFFC627)
    val text = if (red) Color(0xFFB0261E) else Color(0xFFEDEAE3)
    val panel = Color(0xFF12141B)

    // Simpan setiap perubahan pengaturan secara otomatis.
    LaunchedEffect(speed, iso, focus, tab, brighten, lens, wb, align, grid, timer, red) {
        prefs.edit()
            .putInt("speed_index", speed)
            .putFloat("iso", iso)
            .putFloat("focus", focus)
            .putString("tab", tab)
            .putBoolean("brighten", brighten)
            .putInt("lens", lens)
            .putInt("white_balance", wb)
            .putBoolean("star_alignment", align)
            .putBoolean("grid", grid)
            .putInt("timer_seconds", timer)
            .putBoolean("night_mode", red)
            .apply()
    }

    // Pulihkan thumbnail foto terakhir meskipun aplikasi sempat ditutup.
    LaunchedEffect(Unit) {
        val restored = withContext(Dispatchers.IO) {
            BitmapFactory.decodeFile(java.io.File(context.filesDir, "last_photo_preview.jpg").absolutePath)
        }
        if (restored != null) lastPhoto = restored
    }

    LaunchedEffect(texture) {
        while (true) {
            texture?.takeIf { it.isAvailable }?.getBitmap(64, 48)?.let { b ->
                val bins = IntArray(32)
                for (y in 0 until 48) for (x in 0 until 64) {
                    val c = b.getPixel(x, y)
                    bins[(android.graphics.Color.red(c) * 3 + android.graphics.Color.green(c) * 6 + android.graphics.Color.blue(c)) / 80]++
                }
                b.recycle()
                histogram = bins
            }
            delay(500)
        }
    }
    LaunchedEffect(status, speed, iso, focus, busy, wb) {
        camera?.kelvin = wb
        if (!busy) camera?.updatePreview(speeds[speed], iso.toInt(), focus)
    }
    val openCamera: (SurfaceTexture) -> Unit = { surfaceTexture ->
        camera?.close()
        camera = null
        status = "Menghubungkan kamera…"
        try {
            val fresh = CameraController(context, lens)
            camera = fresh
            fresh.open(surfaceTexture) { message ->
                Handler(Looper.getMainLooper()).post {
                    if (camera === fresh) status = message
                }
            }
        } catch (e: Exception) {
            status = "Kamera gagal: ${e.message ?: e.javaClass.simpleName}"
        }
    }
    val latestOpenCamera by rememberUpdatedState(openCamera)

    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                androidx.lifecycle.Lifecycle.Event.ON_PAUSE,
                androidx.lifecycle.Lifecycle.Event.ON_STOP -> {
                    camera?.close()
                    camera = null
                    status = "Kamera dijeda"
                }
                androidx.lifecycle.Lifecycle.Event.ON_RESUME -> {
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
        }
    }

    @Composable fun chip(title: String, value: String, active: Boolean, onClick: () -> Unit) {
        Column(Modifier.clickable(enabled = !busy, onClick = onClick).padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(title, color = if (active) accent else text, fontSize = 11.sp)
            Text(value, color = if (active) accent else text, fontSize = 15.sp)
        }
    }

    Column(Modifier.fillMaxSize().background(Color.Black).systemBarsPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
        // Bar atas: tiga tombol sama lebar; pengaturan lain ada di dalam MENU.
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            chip("MENU", if (menu == "MENU") "▲" else "▼", menu == "MENU") { menu = if (menu == "MENU") "" else "MENU" }
            chip("TIMER", if (timer == 0) "OFF" else "${timer}s", menu == "TIMER" || timer > 0) { menu = if (menu == "TIMER") "" else "TIMER" }
            chip("FORMAT", if (camera?.raw == false) "JPEG" else "RAW", false) {}
        }
        if (menu == "TIMER") Row(Modifier.fillMaxWidth().background(panel, RoundedCornerShape(16.dp)), horizontalArrangement = Arrangement.SpaceEvenly) {
            for (seconds in listOf(0, 2, 5, 10)) chip("TIMER", if (seconds == 0) "OFF" else "${seconds}s", timer == seconds) { timer = seconds; menu = "" }
        }
        if (menu == "MENU") Row(Modifier.fillMaxWidth().background(panel, RoundedCornerShape(16.dp)).horizontalScroll(rememberScrollState())) {
            chip("BINTANG", if (align && camera?.raw == true) "KUNCI" else "OFF", align) { align = !align }
            chip("GRID", if (grid) "ON" else "OFF", grid) { grid = !grid }
            if ((camera?.lenses ?: 1) > 1) chip("LENSA", "${lens + 1}", false) {
                texture?.surfaceTexture?.let { t ->
                    lens = (lens + 1) % camera!!.lenses
                    camera?.close()
                    status = "Menyiapkan…"
                    camera = CameraController(context, lens).also { c ->
                        c.open(t) { s -> Handler(Looper.getMainLooper()).post { status = s } }
                    }
                }
            }
            chip("STACK", if (brighten) "TERANG" else "BERSIH", false) { brighten = !brighten }
            chip("MODE", if (red) "MALAM" else "NORMAL", red) { red = !red }
        }
        Box(Modifier.weight(1f).padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
            Box(Modifier.aspectRatio(3f / 4f).clip(RoundedCornerShape(20.dp))) {
                key(generation) {
                    AndroidView(modifier = Modifier.fillMaxSize(), factory = {
                        TextureView(it).apply {
                            texture = this
                            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                override fun onSurfaceTextureAvailable(t: SurfaceTexture, w: Int, h: Int) {
                                    latestOpenCamera(t)
                                }
                                override fun onSurfaceTextureSizeChanged(t: SurfaceTexture, w: Int, h: Int) {}
                                override fun onSurfaceTextureDestroyed(t: SurfaceTexture): Boolean {
                                    camera?.close()
                                    camera = null
                                    texture = null
                                    status = "Menyiapkan…"
                                    generation++
                                    return true
                                }
                                override fun onSurfaceTextureUpdated(t: SurfaceTexture) {}
                            }
                        }
                    })
                }
                Canvas(Modifier.fillMaxSize()) {
                    if (grid) for (i in 1..2) {
                        val c = text.copy(alpha = 0.25f)
                        drawLine(c, Offset(size.width * i / 3, 0f), Offset(size.width * i / 3, size.height))
                        drawLine(c, Offset(0f, size.height * i / 3), Offset(size.width, size.height * i / 3))
                    }
                }
                Canvas(Modifier.align(Alignment.TopEnd).padding(12.dp).size(96.dp, 40.dp).background(Color(0x88000000))) {
                    val max = histogram.max().coerceAtLeast(1)
                    val bar = size.width / 32
                    histogram.forEachIndexed { i, v ->
                        val height = size.height * v / max
                        drawRect(accent, Offset(i * bar, size.height - height), Size(bar, height))
                    }
                }
            }
        }
        Column(Modifier.fillMaxWidth().background(panel, RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)).padding(horizontal = 12.dp, vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(status, color = accent, fontSize = 12.sp, letterSpacing = 1.sp)
            camera?.let { c ->
                val isos = (listOf(50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250, 1600, 2000, 2500, 3200, 4000, 5000, 6400, 8000, 10000, 12800)
                    .filter { it in c.minIso..c.maxIso } + c.minIso + c.maxIso).distinct().sorted()
                if (tab == "SPEED" && c.manual) Ruler(speeds.map(::label), speed, !busy, accent, text) { speed = it }
                if (tab == "ISO" && c.manual) Ruler(isos.map { "$it" }, isos.indices.minBy { kotlin.math.abs(isos[it] - iso) }, !busy, accent, text) { iso = isos[it].toFloat() }
                if (tab == "WB") Ruler((23..100).map { "${it * 100}" }, wb / 100 - 23, !busy, accent, text) { wb = (it + 23) * 100 }
                if (tab == "FOCUS" && c.minFocus > 0f) Ruler(List(41) { if (it == 0) "∞" else "%.2f".format(c.minFocus * it / 40) }, (focus / c.minFocus * 40).roundToInt(), !busy, accent, text) { focus = c.minFocus * it / 40 }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    chip("WB", "$wb", tab == "WB") { tab = "WB" }
                    chip("SPEED", if (c.manual) label(speeds[speed]) else "AUTO", tab == "SPEED") { tab = "SPEED" }
                    chip("ISO", if (c.manual) "${iso.toInt()}" else "AUTO", tab == "ISO") { tab = "ISO" }
                    chip("FOCUS", if (c.minFocus == 0f) "TETAP" else if (focus == 0f) "∞" else "%.1f".format(focus), tab == "FOCUS") { tab = "FOCUS" }
                }
                val count = c.frames(speeds[speed])
                Text((if (!c.manual) "AUTO • $count frame" else if (count == 1) "EKSPOSUR MURNI • 1 frame" else "STACKING • $count frame") + " • maks sensor ${"%.2f".format(c.maxExposure)}s", color = text, fontSize = 11.sp)
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                Canvas(Modifier.size(90.dp)) {
                    drawArc(accent, -90f, 360f * ring.value, false, style = androidx.compose.ui.graphics.drawscope.Stroke(5.dp.toPx()))
                }
                Box(Modifier.padding(12.dp).size(72.dp).border(4.dp, text, CircleShape).padding(8.dp)
                    .background(if (busy) Color.Gray else accent, CircleShape)
                    .clickable(enabled = !busy && status != "Menyiapkan…") {
                        busy = true
                        c.align = align
                        scope.launch {
                            for (i in timer downTo 1) { status = "Timer $i"; delay(1000) }
                            // Satu putaran cincin selama durasi shutter; diam penuh bila masih memproses.
                            val spin = launch {
                                ring.snapTo(0f)
                                ring.animateTo(1f, androidx.compose.animation.core.tween((speeds[speed] * 1000).toInt(), easing = androidx.compose.animation.core.LinearEasing))
                            }
                            status = withContext(Dispatchers.IO) {
                                c.capture(speeds[speed], iso.toInt(), focus, brighten) { n, total ->
                                    Handler(Looper.getMainLooper()).post {
                                        status = "Frame $n/$total, jangan gerakkan HP"
                                    }
                                }
                            }
                            spin.cancel()
                            ring.snapTo(0f)
                            c.lastSavedUri?.let { uri ->
                                lastPhotoUri = uri
                                prefs.edit().putString("last_saved_uri", uri.toString()).apply()
                            }
                            // Simpan thumbnail internal agar tetap tampil setelah aplikasi dibuka kembali.
                            c.thumbnail?.let { source ->
                                val preview = source.copy(Bitmap.Config.ARGB_8888, false)
                                withContext(Dispatchers.IO) {
                                    java.io.File(context.filesDir, "last_photo_preview.jpg").outputStream().use { out ->
                                        preview.compress(Bitmap.CompressFormat.JPEG, 88, out)
                                    }
                                }
                                lastPhoto?.takeIf { it !== preview }?.recycle()
                                lastPhoto = preview
                            }
                            busy = false
                        }
                    })
                }
                lastPhoto?.let { photo ->
                    Box(
                        Modifier.align(Alignment.CenterEnd)
                            .padding(end = 18.dp)
                            .size(width = 54.dp, height = 68.dp)
                            .border(2.dp, accent, RoundedCornerShape(8.dp))
                            .clip(RoundedCornerShape(7.dp))
                            .background(Color(0xCC12141B))
                            .clickable(enabled = lastPhotoUri != null && !busy) {
                                val uri = lastPhotoUri
                                if (uri != null) {
                                    try {
                                        val mime = context.contentResolver.getType(uri) ?: "*/*"
                                        val viewIntent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
                                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        context.startActivity(Intent.createChooser(viewIntent, "Buka foto dengan"))
                                    } catch (_: Exception) {
                                        status = "Foto tidak dapat dibuka"
                                    }
                                }
                            }
                    ) {
                        Image(
                            bitmap = photo.asImageBitmap(),
                            contentDescription = "Buka foto terakhir di Galeri",
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Crop
                        )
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
            Text(labels[index], color = accent, fontSize = 17.sp)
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