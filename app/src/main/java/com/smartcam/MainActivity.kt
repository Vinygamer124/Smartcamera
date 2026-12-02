package com.smartcam

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import com.smartcam.ui.CameraScreen

class MainActivity : ComponentActivity() {
    private lateinit var cam: SmartCamera

    private val perms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        cam.onResume(granted(Manifest.permission.CAMERA))
    }

    private fun granted(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) // phơi sáng dài: không tắt màn hình
        WindowCompat.setDecorFitsSystemWindows(window, false)
        cam = SmartCamera(applicationContext, Settings())
        setContent { MaterialTheme(colorScheme = darkColorScheme()) { CameraScreen(cam) } }
    }

    override fun onResume() {
        super.onResume()
        if (granted(Manifest.permission.CAMERA)) cam.onResume(true)
        else perms.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
    }

    override fun onPause() { cam.onPause(); super.onPause() }
    override fun onDestroy() { cam.destroy(); super.onDestroy() }
}
