package com.antigravity.piusbcamera

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.antigravity.piusbcamera.ui.PiCameraScreen
import com.antigravity.piusbcamera.ui.theme.PiUSBCameraTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Keep display awake while monitoring or recording the Raspberry Pi 3B+ wireless camera feed
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        setContent {
            PiUSBCameraTheme(darkTheme = true) {
                PiCameraScreen()
            }
        }
    }
}
