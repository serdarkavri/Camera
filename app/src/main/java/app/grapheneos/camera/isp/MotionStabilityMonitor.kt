package app.grapheneos.camera.isp

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.sqrt

/**
 * Sadece Gece Modu açıkken aktif olan düşük güç tüketimli IMU stabilite sensörü.
 * Nefes alıp verme ve elde mikro titremeyi anlık ölçer (0.0 = yoğun hareket, 1.0 = kaya gibi sabit).
 */
class MotionStabilityMonitor(context: Context) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gyroSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val accelSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)

    @Volatile
    private var isListening = false

    @Volatile
    private var smoothedGyroMag = 0f

    @Volatile
    private var smoothedAccelMag = 0f

    @Volatile
    var stabilityScore: Float = 1.0f
        private set

    var onStabilityUpdate: ((score: Float, label: String) -> Unit)? = null
    private var lastNotifyMs = 0L

    fun start() {
        if (isListening) return
        isListening = true
        smoothedGyroMag = 0f
        smoothedAccelMag = 0f
        stabilityScore = 1.0f
        gyroSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
        accelSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
    }

    fun stop() {
        if (!isListening) return
        isListening = false
        sensorManager.unregisterListener(this)
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_GYROSCOPE -> {
                val gx = event.values[0]
                val gy = event.values[1]
                val gz = event.values[2]
                val mag = sqrt(gx * gx + gy * gy + gz * gz)
                smoothedGyroMag = smoothedGyroMag * 0.72f + mag * 0.28f
            }
            Sensor.TYPE_LINEAR_ACCELERATION -> {
                val ax = event.values[0]
                val ay = event.values[1]
                val az = event.values[2]
                val mag = sqrt(ax * ax + ay * ay + az * az)
                smoothedAccelMag = smoothedAccelMag * 0.75f + mag * 0.25f
            }
        }

        // Nefes titremesi (~0.04 - 0.14 rad/s) ve el hareketi (>0.25 rad/s) için hassas ölçekleme
        val gyroPenalty = (smoothedGyroMag / 0.35f).coerceIn(0f, 1f)
        val accelPenalty = (smoothedAccelMag / 0.85f).coerceIn(0f, 1f)
        val score = (1.0f - (gyroPenalty * 0.72f + accelPenalty * 0.28f)).coerceIn(0.05f, 1.0f)
        stabilityScore = score

        val now = System.currentTimeMillis()
        if (now - lastNotifyMs >= 160L) {
            lastNotifyMs = now
            val label = when {
                score >= 0.82f -> "Sabit • En İyi Netlik"
                score >= 0.56f -> "Hafif Hareket • Sabit Tutun"
                else -> "Titreme Algılandı • Sabit Tutun"
            }
            onStabilityUpdate?.invoke(score, label)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
