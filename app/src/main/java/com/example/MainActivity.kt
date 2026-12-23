package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.example.ui.ViewerDashboardScreen
import com.example.ui.theme.ChannelPulseTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            // Broadcast Studio dark palette by default; private viewer mode (no sign-in, no DB).
            ChannelPulseTheme(darkTheme = true) {
                ViewerDashboardScreen()
            }
        }
    }
}
