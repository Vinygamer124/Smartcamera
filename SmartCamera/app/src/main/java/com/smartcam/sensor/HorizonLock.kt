package com.smartcam.sensor

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import com.smartcam.util.Geo
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.sqrt

/**
 * Góc nghiêng (roll) của thiết bị quanh trục nhìn, theo chiều kim đồng hồ.
 * Bộ lọc bù: con quay (nhanh, trơn) + gia tốc kế (trọng lực, chống trôi).
 * Gia tốc kế bị bỏ qua khi máy đang rung mạnh hoặc nằm ngang (trọng lực song song trục camera).
 */
class HorizonLock(ctx: Context) : SensorEventListener {
    private val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val hasGyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null
    @Volatile var rollCw = 0f; private set
    private var init = false
    private var lastGyroNs = 0L

    fun start() {
        sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        lastGyroNs = 0L
    }

    fun stop() = sm.unregisterListener(this)

    override fun onSensorChanged(e: SensorEvent) {
        when (e.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> {
                val ax = e.values[0]; val ay = e.values[1]; val az = e.values[2]
                val n = sqrt(ax * ax + ay * ay + az * az)
                if (hypot(ax, ay) > 3f && abs(n - 9.81f) < 2f) {
                    val acc = atan2(-ax, ay)
                    if (!init) { rollCw = acc; init = true }
                    else {
                        val w = if (hasGyro) 0.03f else 0.2f
                        rollCw = Geo.wrap(rollCw + Geo.wrap(acc - rollCw) * w)
                    }
                }
            }
            Sensor.TYPE_GYROSCOPE -> {
                if (lastGyroNs != 0L) {
                    val dt = (e.timestamp - lastGyroNs) * 1e-9f
                    rollCw = Geo.wrap(rollCw - e.values[2] * dt) // gz dương = ngược chiều kim đồng hồ
                }
                lastGyroNs = e.timestamp
            }
        }
    }

    override fun onAccuracyChanged(s: Sensor?, a: Int) {}
}
