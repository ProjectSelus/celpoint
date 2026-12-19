package com.celpoint.app.camera

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import com.celpoint.core.common.model.SensorTelemetry
import com.celpoint.feature.camera.SensorGuard

/**
 * Monitora TYPE_LIGHT (ativação de ganho de exposição noturno, sem LED flash)
 * e TYPE_ACCELEROMETER (detecção de violação física / tamper).
 */
class AndroidSensorMonitor(
    context: Context,
    private val getTamperSensitivityG: () -> Float,
    private val getLowLightLuxThreshold: () -> Float,
    private val onTamper: (deltaG: Float) -> Unit,
    private val onLowLightChanged: (lowLightActive: Boolean, lux: Float) -> Unit
) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val guard = SensorGuard()
    private var registered = false

    @Synchronized
    fun start() {
        if (registered) return
        val sm = sensorManager ?: return
        sm.getDefaultSensor(Sensor.TYPE_LIGHT)?.let {
            sm.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
        }
        sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
            sm.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
        }
        registered = true
    }

    @Synchronized
    fun stop() {
        if (!registered) return
        runCatching { sensorManager?.unregisterListener(this) }
        registered = false
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_LIGHT -> {
                val lux = event.values.firstOrNull() ?: return
                val changed = guard.onLightLux(lux, getLowLightLuxThreshold())
                if (changed) {
                    onLowLightChanged(guard.snapshot().lowLightActive, lux)
                }
            }
            Sensor.TYPE_ACCELEROMETER -> {
                if (event.values.size < 3) return
                val triggered = guard.onAccelerometer(
                    event.values[0],
                    event.values[1],
                    event.values[2],
                    getTamperSensitivityG()
                )
                if (triggered) {
                    onTamper(guard.snapshot().accelDeltaG)
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    fun snapshot(): SensorTelemetry = guard.snapshot()
}
