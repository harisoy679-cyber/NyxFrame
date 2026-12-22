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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
        window.decorView.systemUiVisibility = 0
        setContent { MaterialTheme(colorScheme = darkColorScheme(primary = Violet, secondary = Pink)) { NyxCameraScreen() } }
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
    var surfaceReady by remember { mutableStateOf(false) }
    var cameraReady by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableIntStateOf(0) }
    var frameTarget by remember { mutableIntStateOf(1) }
    var message by remember { mutableStateOf("Menyiapkan kamera…") }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permission = granted
        message = if (granted) "Menghubungkan kamera…" else "Izin kamera diperlukan."
    }

    DisposableEffect(controller) { onDispose { controller.close() } }
    LaunchedEffect(Unit) { if (!permission) permissionLauncher.launch(Manifest.permission.CAMERA) }

    val maxNativeSeconds = remember { controller.maxExposureSeconds().coerceIn(0.1, 45.0).toFloat() }
    val frameCount = ceil(shutter / maxNativeSeconds).toInt().coerceIn(1, 15)
    var textureView by remember { mutableStateOf<TextureView?>(null) }

    LaunchedEffect(permission, surfaceReady, textureView) {
        val view = textureView
        if (permission && surfaceReady && view != null && view.isAvailable) {
            controller.open(view.surfaceTexture!!) { opened ->
                cameraReady = opened
                message = if (opened) "Kamera siap" else "Kamera gagal dibuka"
                if (opened) controller.startPreview(view.surfaceTexture!!) { previewOk ->
                    cameraReady = previewOk
                    message = if (previewOk) "Kamera siap" else "Preview kamera gagal"
                }
            }
        }
    }

    Column(Modifier.fillMaxSize().background(Night).padding(horizontal = 14.dp, vertical = 10.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("NYXFRAME", color = Pink, style = MaterialTheme.typography.titleLarge)
            Text("EXPERT RAW", color = Color.LightGray, fontSize = 11.sp)
        }
        Text(message, color = Color.LightGray, fontSize = 12.sp)
        Spacer(Modifier.height(8.dp))
        Box(Modifier.weight(1f).fillMaxWidth().clip(MaterialTheme.shapes.large).background(Color.Black)) {
            AndroidView(
                factory = { ctx ->
                    TextureView(ctx).also { view ->
                        textureView = view
                        view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(surface: android.graphics.SurfaceTexture, width: Int, height: Int) {
                                textureView = view
                                surfaceReady = true
                            }
                            override fun onSurfaceTextureSizeChanged(surface: android.graphics.SurfaceTexture, width: Int, height: Int) {}
                            override fun onSurfaceTextureDestroyed(surface: android.graphics.SurfaceTexture): Boolean {
                                surfaceReady = false
                                cameraReady = false
                                controller.close()
                                return true
                            }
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
        Column(Modifier.fillMaxWidth().heightIn(max = 310.dp).verticalScroll(rememberScrollState())) {
            Spacer(Modifier.height(8.dp))
            Text("SHUTTER  •  ${shutter.toInt()}s", color = Pink, fontSize = 13.sp)
            Slider(value = shutter, onValueChange = { shutter = it }, valueRange = 1f..45f)
            Text("ISO  •  ${iso.toInt()}", color = Pink, fontSize = 13.sp)
            Slider(value = iso, onValueChange = { iso = it }, valueRange = 100f..3200f, steps = 30)
            Text("FOCUS  •  ${if (focus == 0f) "∞" else "%.1f".format(focus) + " D"}", color = Pink, fontSize = 13.sp)
            Slider(value = focus, onValueChange = { focus = it }, valueRange = 0f..5f, steps = 9)
            Text("ASTRO • ${frameCount} frame • Maks. ${"%.1f".format(maxNativeSeconds)}s/frame", color = Color.LightGray, fontSize = 11.sp)
            Button(
                onClick = {
                    if (busy || !cameraReady) return@Button
                    busy = true
                    progress = 0
                    frameTarget = frameCount
                    message = "Mengambil frame 0/$frameTarget…"
                    scope.launch {
                        val actualFrames = withContext(Dispatchers.IO) {
                            val perFrameSeconds = (shutter / frameCount).coerceAtMost(maxNativeSeconds)
                            controller.captureBurst(
                                (perFrameSeconds * 1_000_000_000L).toLong(),
                                iso.toInt(),
                                focus,
                                frameCount
                            ) { done ->
                                progress = done
                                message = "Mengambil frame $done/$frameTarget…"
                            }
                        }
                        busy = false
                        message = if (actualFrames > 0) {
                            "Capture selesai: $actualFrames/$frameTarget frame. Alignment dan stacking lanjutan belum aktif."
                        } else {
                            "Capture gagal. Coba kurangi shutter atau jumlah frame."
                        }
                    }
                },
                enabled = cameraReady && !busy,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = Violet)
            ) {
                if (busy) {
                    CircularProgressIndicator(Modifier.size(18.dp), color = Color.White, strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("CAPTURE $progress/$frameTarget")
                } else Text("AMBIL FOTO • $frameCount FRAME")
            }
        }
    }
}
