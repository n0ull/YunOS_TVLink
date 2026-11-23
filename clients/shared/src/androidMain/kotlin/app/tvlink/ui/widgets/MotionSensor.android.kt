package app.tvlink.ui.widgets

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import app.tvlink.platform.AndroidPlatform

actual fun hasMotionSensor(): Boolean {
    if (!AndroidPlatform.isInitialized) return false
    val mgr = AndroidPlatform.appContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return false
    return mgr.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null ||
        mgr.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null
}

actual class MotionSensor actual constructor() {
    private var sm: SensorManager? = null
    private var listener: SensorEventListener? = null

    actual fun start(
        onAccel: (x: Float, y: Float, z: Float) -> Unit,
        onGyro: (x: Float, y: Float, z: Float) -> Unit,
    ) {
        stop()
        val ctx = AndroidPlatform.appContext
        val mgr = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        sm = mgr
        val li =
            object : SensorEventListener {
                override fun onSensorChanged(e: SensorEvent) {
                    when (e.sensor.type) {
                        Sensor.TYPE_ACCELEROMETER -> onAccel(e.values[0], e.values[1], e.values[2])
                        Sensor.TYPE_GYROSCOPE -> onGyro(e.values[0], e.values[1], e.values[2])
                    }
                }

                override fun onAccuracyChanged(
                    sensor: Sensor?,
                    accuracy: Int,
                ) {
                    // SensorEventListener 接口要求实现，精度变化本场景无需处理
                }
            }
        listener = li
        mgr.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
            mgr.registerListener(li, it, SensorManager.SENSOR_DELAY_GAME)
        }
        mgr.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let {
            mgr.registerListener(li, it, SensorManager.SENSOR_DELAY_GAME)
        }
    }

    actual fun stop() {
        listener?.let { sm?.unregisterListener(it) }
        listener = null
    }
}
