package com.smartcam.ui

import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.smartcam.*

@Composable
fun CameraScreen(cam: SmartCamera) {
    val s = cam.settings
    var panel by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(modifier = Modifier.fillMaxSize(), factory = { ctx ->
            SurfaceView(ctx).apply {
                holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(h: SurfaceHolder) {}
                    override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) { cam.gl.setPreviewSurface(h.surface, w, hh); cam.onSurface(true) }
                    override fun surfaceDestroyed(h: SurfaceHolder) { cam.onSurface(false); cam.gl.setPreviewSurface(null, 0, 0) }
                })
            }
        })

        Column(Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(8.dp)) {
            if (cam.status.isNotEmpty()) Text(cam.status, color = Color.White, style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.background(Color(0x99000000), CircleShape).padding(horizontal = 12.dp, vertical = 4.dp))
            if (cam.cameraLabel.isNotEmpty()) Text(cam.cameraLabel, color = Color(0xFFBBBBBB), style = MaterialTheme.typography.labelSmall)
            if (cam.recording) Text("● ${cam.recSeconds / 60}:${"%02d".format(cam.recSeconds % 60)}", color = Color.Red)
            if (cam.progress > 0f) LinearProgressIndicator(progress = { cam.progress }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
        }

        Column(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            if (panel) SettingsPanel(cam)
            Row(Modifier.padding(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Mode.values().forEach { m ->
                    FilterChip(selected = s.mode == m, onClick = { cam.setMode(m) }, label = { Text(m.label) })
                }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = { panel = !panel }) { Text(if (panel) "Đóng" else "Tuỳ chỉnh", color = Color.White) }
                Box(Modifier.size(76.dp).clip(CircleShape).border(4.dp, Color.White, CircleShape).padding(8.dp)
                    .clip(CircleShape).background(if (cam.recording) Color.Red else Color.White)
                    .clickable { if (cam.busy && s.mode == Mode.NIGHT) cam.cancelNightCapture() else cam.shutter() })
                TextButton(onClick = { cam.switchCamera() }) { Text("Đổi cam", color = Color.White) }
            }
        }
    }
}

@Composable
private fun <T> Chips(title: String, items: List<T>, sel: T, label: (T) -> String, onSel: (T) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(title, color = Color.White, modifier = Modifier.width(92.dp), style = MaterialTheme.typography.labelMedium)
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items.forEach { FilterChip(selected = it == sel, onClick = { onSel(it) }, label = { Text(label(it), style = MaterialTheme.typography.labelSmall) }) }
        }
    }
}

@Composable
private fun SettingsPanel(cam: SmartCamera) {
    val s = cam.settings
    Column(Modifier.fillMaxWidth().heightIn(max = 340.dp).background(Color(0xCC000000)).verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Chips("Hướng hình", listOf(0, 90, 180, 270), cam.rotOffset, { "$it°" }) { cam.applyRotOffset(it) }
        Chips("Tỉ lệ", Aspect.values().toList(), s.aspect, { it.label }) { cam.setAspect(it) }
        if (s.mode != Mode.PHOTO) Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Chống rung", color = Color.White, modifier = Modifier.width(92.dp), style = MaterialTheme.typography.labelMedium)
            Switch(checked = s.stabilize, onCheckedChange = { s.stabilize = it })
        }
        Chips("Khoá ngang", HorizonMode.values().toList(), s.horizon, { it.label }) { s.horizon = it }
        if (s.horizon != HorizonMode.OFF) Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Đảo chiều", color = Color.White, modifier = Modifier.width(92.dp), style = MaterialTheme.typography.labelMedium)
            Switch(checked = s.invertRoll, onCheckedChange = { s.invertRoll = it })
        }
        Chips("Giả lập log", LogProfile.values().toList(), s.log, { it.label }) { s.log = it }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Khử sương", color = Color.White, modifier = Modifier.width(92.dp), style = MaterialTheme.typography.labelMedium)
            Switch(checked = s.dehaze, onCheckedChange = { s.dehaze = it })
            if (s.dehaze) Slider(value = s.dehazeStrength, onValueChange = { s.dehazeStrength = it }, valueRange = 0.2f..1f, modifier = Modifier.weight(1f).padding(start = 8.dp))
        }
        if (s.mode == Mode.NIGHT) {
            Chips("Ghép khung", NightBlend.values().toList(), s.nightBlend, { it.label }) { s.nightBlend = it }
            val opts = listOf(30, 60, 90, 120, 300, 600, 1800)
            Chips("Phơi sáng", opts, s.nightSeconds, { if (it >= 60) "${it / 60}p" else "${it}s" }) { s.nightSeconds = it }
            Chips("ISO", listOf(200, 400, 800, 1600), s.nightIso, { it.toString() }) { s.nightIso = it }
            Text("Chạm nút chụp lần nữa để dừng sớm và ghép phần đã có.", color = Color(0xFFBBBBBB), style = MaterialTheme.typography.labelSmall)
        }
    }
}
