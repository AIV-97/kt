package com.fraschze97.fras31eq

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.PI

/**
 * Pengelola Dynamic Head-Tracked 3D Spatial Audio berbasis sensor Rotation Vector / Gyroscope.
 * Menghitung sudut toleh kepala (Yaw) secara real-time dan mengirimnya ke mesin C++ 64-Bit
 * untuk pemrosesan Binaural HRTF (ITD + ILD).
 */
object HeadTrackingSpatialManager : SensorEventListener {

    private var sensorManager: SensorManager? = null
    private var rotationSensor: Sensor? = null
    private var isTrackingEnabled = false
    private var isListening = false
    private var needsAutoCenter = true

    private var centerYawDeg = 0f
    private var lastRawYawDeg = 0f
    private var smoothedYawDeg = 0f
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
            rotationSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
                ?: sensorManager?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        }
        val sensor = rotationSensor ?: return false
        isTrackingEnabled = true
        needsAutoCenter = true
        if (!isListening) {
            isListening = sensorManager?.registerListener(
                this,
                sensor,
                SensorManager.SENSOR_DELAY_GAME
            ) == true
        }
        smoothedYawDeg = 0f
        HiResDacManager.updateHeadTracking(true, 0.0)
        uiListener?.invoke(0f)
        return isListening
    }

    fun stopTracking() {
        isTrackingEnabled = false
        needsAutoCenter = true
        if (isListening) {
            sensorManager?.unregisterListener(this)
            isListening = false
        }
        smoothedYawDeg = 0f
        HiResDacManager.updateHeadTracking(false, 0.0)
        uiListener?.invoke(0f)
    }

    fun recenter() {
        needsAutoCenter = false
        centerYawDeg = lastRawYawDeg
        smoothedYawDeg = 0f
        HiResDacManager.updateHeadTracking(isTrackingEnabled, 0.0)
        uiListener?.invoke(0f)
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (!isTrackingEnabled || event == null) return

        SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
        SensorManager.getOrientation(rotationMatrix, orientationAngles)

        // orientationAngles[0] adalah Azimuth / Yaw dalam radian (-PI sampai PI)
        val rawYawDeg = (orientationAngles[0] * 180.0 / PI).toFloat()
        lastRawYawDeg = rawYawDeg

        // Otomatis kalibrasi titik tengah (0°) pada pembacaan sensor pertama
        if (needsAutoCenter) {
            centerYawDeg = rawYawDeg
            smoothedYawDeg = 0f
            needsAutoCenter = false
            HiResDacManager.updateHeadTracking(true, 0.0)
            uiListener?.invoke(0f)
            return
        }

        // Hitung selisih sudut terhadap posisi tengah (wrap-around -180..180)
        var relativeYaw = rawYawDeg - centerYawDeg
        while (relativeYaw > 180f) relativeYaw -= 360f
        while (relativeYaw < -180f) relativeYaw += 360f

        // Batasi sudut efektif HRTF di -75..+75 derajat dan haluskan gerakan (EMA filter)
        val clampedYaw = relativeYaw.coerceIn(-75f, 75f)
        smoothedYawDeg += (clampedYaw - smoothedYawDeg) * 0.28f

        HiResDacManager.updateHeadTracking(true, smoothedYawDeg.toDouble())

        val now = System.currentTimeMillis()
        if (now - lastCallbackTime > 80L) {
            lastCallbackTime = now
            uiListener?.invoke(smoothedYawDeg)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        // Tidak diperlukan untuk mode audio spatial
    }
}
