package com.smartcam.app

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.atan2
import kotlin.math.hypot

/** How far the phone is rotated clockwise from level, whichever way up the screen is. */
class LevelSensor(context: Context) : SensorEventListener {
    private val manager = context.getSystemService(SensorManager::class.java)
    private val sensor = manager.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    @Volatile private var x = 0f
    @Volatile private var y = 0f

    fun start() { sensor?.let { manager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) } }
    fun stop() = manager.unregisterListener(this)

    /** Null when the phone points so far up or down that "level" has no meaning. */
    fun roll(displayDegrees: Int): Float? = roll(x, y, displayDegrees)

    override fun onSensorChanged(e: SensorEvent) {
        x += SMOOTHING * (e.values[0] - x)
        y += SMOOTHING * (e.values[1] - y)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    companion object {
        private const val SMOOTHING = 0.2f

        fun roll(x: Float, y: Float, displayDegrees: Int): Float? {
            if (hypot(x, y) < 3.5f) return null
            val degrees = Math.toDegrees(atan2(-x, y).toDouble()).toFloat() + displayDegrees
            return (degrees + 540f) % 360f - 180f
        }
    }
}
