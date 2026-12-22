package com.nyxframe.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.TextureView
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.nyxframe.app.camera.CameraController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.ceil

private val Night = Color(0xFF0B0D17)
private val Violet = Color(0xFF7B2CBF)
private val Pink = Color(0xFFE0AACE)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = android.graphics.Color.rgb(11, 13, 23)
        window.navigationBarColor = android.graphics.Color.rgb(11, 13, 23)
        setContent { MaterialTheme(colorScheme = darkColorScheme()) { NyxCameraScreen() } }
    }
}

@Composable
private fun NyxCameraScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val controller = remember { CameraController(context) }
    var shutter by remember { mutableFloatStateOf(2f) }
    var iso by remember { mutableFloatStateOf(800f) }
    var focus by remember { mutableFloatStateOf(0f) }
    var permission by remember { mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    var texture by remember { mutableStateOf<TextureView?>(null) }
    var surfaceReady by remember { mutableStateOf(false) }
    var ready by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("Menyiapkan kamera…") }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permission = granted
        if (!granted) message = "Izin kamera diperlukan untuk menggunakan NyxFrame."
    }

    DisposableEffect(Unit) { onDispose { controller.close() } }
    LaunchedEffect(Unit) { if (!permission) permissionLauncher.launch(Manifest.permission.CAMERA) }
    LaunchedEffect(permission, texture, surfaceReady) {
        val view = texture
        if (permission && surfaceReady && view != null && view.isAvailable) {
            controller.open(view.surfaceTexture!!) { opened ->
                ready = opened
                message = if (opened) "Kamera siap" else "Kamera tidak dapat dibuka"
                if (opened) controller.startPreview(view.surfaceTexture!!)
            }
        }
    }

    val maxNativeSeconds = controller.maxExposureSeconds().coerceIn(0.1, 45.0).toFloat()
    val frameCount = ceil(shutter / maxNativeSeconds).toInt().coerceAtLeast(1)
    Column(Modifier.fillMaxSize().background(Night).padding(12.dp)) {
        Text("NYXFRAME", color = Pink, style = MaterialTheme.typography.titleLarge)
        Text(message, color = Color.LightGray, style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.height(10.dp))
        Box(Modifier.weight(1f).fillMaxWidth().background(Color.Black)) {
            AndroidView(
                factory = { ctx ->
                    TextureView(ctx).also { view ->
                        texture = view
                        view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(surface: android.graphics.SurfaceTexture, width: Int, height: Int) { texture = view; surfaceReady = true }
                            override fun onSurfaceTextureSizeChanged(surface: android.graphics.SurfaceTexture, width: Int, height: Int) {}
                            override fun onSurfaceTextureDestroyed(surface: android.graphics.SurfaceTexture): Boolean { surfaceReady = false; controller.close(); ready = false; return true }
                            override fun onSurfaceTextureUpdated(surface: android.graphics.SurfaceTexture) {}
                        }
                    }
                },
                modifier = Modifier.fillMaxSize()
            )
            if (!permission) {
                Button(onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) }, modifier = Modifier.align(Alignment.Center)) { Text("Izinkan kamera") }
            }
        }
        Column(Modifier.fillMaxWidth().heightIn(max = 300.dp).verticalScroll(rememberScrollState())) {
            Text("Shutter target: ${shutter.toInt()}s • ${frameCount} frame", color = Pink)
            Slider(value = shutter, onValueChange = { shutter = it }, valueRange = 1f..45f)
            Text("ISO: ${iso.toInt()}", color = Pink)
            Slider(value = iso, onValueChange = { iso = it }, valueRange = 100f..3200f, steps = 30)
            Text("Focus: ${"%.1f".format(focus)} D ${if (focus == 0f) "(∞)" else ""}", color = Pink)
            Slider(value = focus, onValueChange = { focus = it }, valueRange = 0f..5f, steps = 9)
            Button(
                onClick = {
                    busy = true
                    message = "Mengambil ${frameCount} frame…"
                    scope.launch {
                        val frames = withContext(Dispatchers.IO) {
                            controller.captureBurst(
                                (minOf(shutter, maxNativeSeconds) * 1_000_000_000L).toLong(),
                                iso.toInt(), focus, frameCount
                            )
                        }
                        busy = false
                        message = if (frames.isNotEmpty()) "Selesai: ${frames.size}/${frameCount} frame diterima. Penyatuan gambar belum diaktifkan." else "Capture gagal. Periksa batas kamera dan coba lagi."
                    }
                },
                enabled = ready && !busy,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = Violet)
            ) { Text(if (busy) "Memproses…" else "CAPTURE • ${frameCount} FRAME") }
        }
    }
}
