package com.smartcam

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

enum class Mode(val label: String) { PHOTO("Ảnh"), VIDEO("Video"), NIGHT("Đêm") }
enum class HorizonMode(val label: String) { OFF("Tắt"), LIMITED("±15°"), FULL360("360°") }
enum class LogProfile(val label: String) { OFF("Tắt"), GENERIC("Log"), SLOG3("S-Log3"), LOGC("LogC") }
enum class NightBlend(val label: String) { ACCUMULATE("Cộng sáng"), AVERAGE("Trung bình"), LIGHTEN("Vệt sáng") }
enum class Aspect(val label: String, val w: Int, val h: Int) { R3_4("3:4", 3, 4), R4_3("4:3", 4, 3) }

class Settings {
    var mode by mutableStateOf(Mode.PHOTO)
    var aspect by mutableStateOf(Aspect.R3_4)
    var stabilize by mutableStateOf(true)
    var horizon by mutableStateOf(HorizonMode.OFF)
    var horizonLimitDeg by mutableStateOf(15f)
    var invertRoll by mutableStateOf(false)      // đảo chiều nếu thiết bị nào đó lệch dấu
    var log by mutableStateOf(LogProfile.OFF)
    var dehaze by mutableStateOf(false)
    var dehazeStrength by mutableStateOf(0.8f)
    var nightSeconds by mutableStateOf(90)
    var nightIso by mutableStateOf(800)
    var nightBlend by mutableStateOf(NightBlend.ACCUMULATE)
}
