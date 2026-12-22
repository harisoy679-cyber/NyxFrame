package com.nyxframe.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                NyxFrameApp()
            }
        }
    }
}

@Composable
fun NyxFrameApp() {
    var isCameraReady by remember { mutableStateOf(false) }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = Color(0xFF0B0D17)
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = "🌌 NYXFRAME",
                style = MaterialTheme.typography.headlineLarge,
                color = Color(0xFFC77DFF)
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Frame the Night",
                style = MaterialTheme.typography.bodyLarge,
                color = Color(0xFFE0AACE)
            )
            Spacer(modifier = Modifier.height(32.dp))

            Button(
                onClick = { isCameraReady = true },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF7B2CBF))
            ) {
                Text("Mulai Astro Mode")
            }

            if (isCameraReady) {
                Spacer(modifier = Modifier.height(16.dp))
                Text("📷 Kamera siap diinisialisasi...", color = Color.Green)
            }
        }
    }
}
