package dev.glide.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import dev.glide.android.ui.GlideScreen

class MainActivity : ComponentActivity() {
    private val hasMicPermission = mutableStateOf(false)

    private val micLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasMicPermission.value = granted
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        refreshMicPermission()
        val app = application as GlideApp
        setContent {
            GlideScreen(
                controller = app.agentController,
                hasMicPermission = hasMicPermission.value,
                onRequestMicPermission = { micLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                onOpenAccessibilitySettings = {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                },
            )
        }
    }

    override fun onResume() {
        super.onResume()
        refreshMicPermission()
    }

    private fun refreshMicPermission() {
        hasMicPermission.value = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
    }
}
