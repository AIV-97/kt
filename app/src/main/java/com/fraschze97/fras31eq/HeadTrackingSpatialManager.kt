package com.fraschze97.fras31eq

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.PI
import kotlin.math.abs

/**
 * Pengelola Dynamic Head-Tracked 3D Spatial Audio berbasis sensor Rotation Vector / Gyroscope.
 * Dikalibrasi agar terasa nyata, responsif, dan bebas getaran/glitch saat digunakan Live Streaming.
 */
object HeadTrackingSpatialManager : SensorEventListener {

    private var sensorManager: SensorManager? = null
    private var rotationSensor: Sensor? = null
    private var isTrackingEnabled = false
    private var isListening = false

    private var centerYawDeg = 0f
    private var lastRawYawDeg = 0f
    private var smoothedYawDeg = 0f
    private var isCalibratedOnce = false
    private var lastCallbackTime = 0L

    private val rotationMatrix = FloatArray(9)
    private val orientationAngles = FloatArray(3)

    private var uiListener: ((Float) -> Unit)? = null

    fun setUiListener(listener: ((Float) -> Unit)?) {
        uiListener = listener
    }

    fun startTracking(context: Context): Boolean {
        if (sensorManager == null) {
            sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            rotationSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
                ?: sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        }
        val sensor = rotationSensor ?: return false
        isTrackingEnabled = true
        isCalibratedOnce = false
        if (!isListening) {
            isListening = sensorManager?.registerListener(
                this,
                sensor,
                SensorManager.SENSOR_DELAY_GAME
            ) == true
        }
        HiResDacManager.updateHeadTracking(true, 0.0)
        return isListening
    }

    fun stopTracking() {
        isTrackingEnabled = false
        isCalibratedOnce = false
        if (isListening) {
            sensorManager?.unregisterListener(this)
            isListening = false
        }
        smoothedYawDeg = 0f
        HiResDacManager.updateHeadTracking(false, 0.0)
        uiListener?.invoke(0f)
    }

    fun recenter() {
        centerYawDeg = lastRawYawDeg
        smoothedYawDeg = 0f
        isCalibratedOnce = true
        HiResDacManager.updateHeadTracking(isTrackingEnabled, 0.0)
        uiListener?.invoke(0f)
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (!isTrackingEnabled || event == null) return

        SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
        SensorManager.getOrientation(rotationMatrix, orientationAngles)

        val rawYawDeg = (orientationAngles[0] * 180.0 / PI).toFloat()
        lastRawYawDeg = rawYawDeg

        if (!isCalibratedOnce) {
            centerYawDeg = rawYawDeg
            isCalibratedOnce = true
        }

        var relativeYaw = rawYawDeg - centerYawDeg
        while (relativeYaw > 180f) relativeYaw -= 360f
        while (relativeYaw < -180f) relativeYaw += 360f

        // Deadzone mikro 1.5° agar saat HP diam tidak bergetar, namun langsung responsif saat digerakkan
        val adjustedYaw = if (abs(relativeYaw) < 1.5f) 0f else relativeYaw
        val clampedYaw = adjustedYaw.coerceIn(-75f, 75f)
        smoothedYawDeg += (clampedYaw - smoothedYawDeg) * 0.34f

        HiResDacManager.updateHeadTracking(true, smoothedYawDeg.toDouble())

        val now = System.currentTimeMillis()
        if (now - lastCallbackTime > 65L) {
            lastCallbackTime = now
            uiListener?.invoke(smoothedYawDeg)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        // Tidak diperlukan untuk mode audio spatial
    }
}