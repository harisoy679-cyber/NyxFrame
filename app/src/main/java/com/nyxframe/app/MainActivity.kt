package com.nyxframe.app

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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
    var generation by remember { mutableIntStateOf(0) }
    var camera by remember { mutableStateOf<CameraController?>(null) }
    var status by remember { mutableStateOf("Menyiapkan…") }
    var speed by remember { mutableIntStateOf(6) }
    var iso by remember { mutableFloatStateOf(800f) }
    var focus by remember { mutableFloatStateOf(0f) }
    var tab by remember { mutableStateOf("SPEED") }
    var brighten by remember { mutableStateOf(true) }
    var lens by remember { mutableIntStateOf(0) }
    var wb by remember { mutableIntStateOf(0) }
    var align by remember { mutableStateOf(true) }
    var grid by remember { mutableStateOf(true) }
    var texture by remember { mutableStateOf<TextureView?>(null) }
    var histogram by remember { mutableStateOf(IntArray(32)) }
    var force by remember { mutableStateOf(false) }
    var red by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val accent = if (red) Color(0xFFFF3B30) else Color(0xFFFFC627)
    val text = if (red) Color(0xFFB0261E) else Color(0xFFEDEAE3)
    val panel = Color(0xFF12141B)
    val whites = listOf(1 to "AUTO", 5 to "SIANG", 6 to "AWAN", 2 to "PIJAR", 3 to "NEON")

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
        camera?.wb = whites[wb].first
        if (!busy) camera?.updatePreview(speeds[speed], iso.toInt(), focus)
    }
    DisposableEffect(Unit) { onDispose { camera?.close() } }

    @Composable fun chip(title: String, value: String, active: Boolean, onClick: () -> Unit) {
        Column(Modifier.clickable(enabled = !busy, onClick = onClick).padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(title, color = if (active) accent else text, fontSize = 11.sp)
            Text(value, color = if (active) accent else text, fontSize = 15.sp)
        }
    }

    Column(Modifier.fillMaxSize().background(Color.Black).systemBarsPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
            chip("FORMAT", if (camera?.raw == false) "JPEG" else "RAW", true) {}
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
            chip("PAKSA", if (force) "ON" else "OFF", force) { force = !force }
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
                                    try {
                                        camera = CameraController(context, lens).also { c ->
                                            c.open(t) { s -> Handler(Looper.getMainLooper()).post { status = s } }
                                        }
                                    } catch (e: Exception) { status = "Kamera gagal: ${e.message}" }
                                }
                                override fun onSurfaceTextureSizeChanged(t: SurfaceTexture, w: Int, h: Int) {}
                                override fun onSurfaceTextureDestroyed(t: SurfaceTexture): Boolean {
                                    camera?.close(); camera = null; status = "Menyiapkan…"; generation++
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
                if (tab == "SPEED" && c.manual) Slider(speed.toFloat(), { speed = it.roundToInt() }, valueRange = 0f..speeds.lastIndex.toFloat(), enabled = !busy, colors = SliderDefaults.colors(thumbColor = accent, activeTrackColor = accent))
                if (tab == "ISO" && c.manual) Slider(iso, { iso = it }, valueRange = c.minIso.toFloat()..c.maxIso.toFloat(), enabled = !busy, colors = SliderDefaults.colors(thumbColor = accent, activeTrackColor = accent))
                if (tab == "FOCUS" && c.minFocus > 0f) Slider(focus, { focus = it }, valueRange = 0f..c.minFocus, enabled = !busy, colors = SliderDefaults.colors(thumbColor = accent, activeTrackColor = accent))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    chip("WB", whites[wb].second, false) { wb = (wb + 1) % whites.size }
                    chip("SPEED", if (c.manual) label(speeds[speed]) else "AUTO", tab == "SPEED") { tab = "SPEED" }
                    chip("ISO", if (c.manual) "${iso.toInt()}" else "AUTO", tab == "ISO") { tab = "ISO" }
                    chip("FOCUS", if (c.minFocus == 0f) "TETAP" else if (focus == 0f) "∞" else "%.1f".format(focus), tab == "FOCUS") { tab = "FOCUS" }
                }
                val count = c.frames(speeds[speed])
                Text((if (!c.manual) "AUTO • $count frame" else if (count == 1) "EKSPOSUR MURNI • 1 frame" else "STACKING • $count frame") + " • maks sensor ${"%.2f".format(c.maxExposure)}s", color = text, fontSize = 11.sp)
                Box(Modifier.padding(12.dp).size(72.dp).border(4.dp, text, CircleShape).padding(8.dp)
                    .background(if (busy) Color.Gray else accent, CircleShape)
                    .clickable(enabled = !busy && status != "Menyiapkan…") {
                        busy = true
                        c.align = align
                        c.force = force
                        scope.launch {
                            for (i in 3 downTo 1) { status = "Timer $i"; delay(1000) }
                            status = withContext(Dispatchers.IO) {
                                c.capture(speeds[speed], iso.toInt(), focus, brighten) { n, total ->
                                    Handler(Looper.getMainLooper()).post {
                                        status = "Frame $n/$total, jangan gerakkan HP"
                                    }
                                }
                            }
                            busy = false
                        }
                    })
            }
        }
    }
}
