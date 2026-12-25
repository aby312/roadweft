package com.tony.roadsurvey

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.sqrt

data class ImuHudSnapshot(
    val gyroHz: Int,
    val pitchDeg: Float,
    val rollDeg: Float,
    val yawDeg: Float,
    val magValid: Boolean,
    /** Camera axis above the horizon, and picture tilt from level, with the phone held in landscape. */
    val cameraPitchDeg: Float,
    val cameraLevelDeg: Float
)

class ImuLogger(context: Context) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    private val gyroSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val gyroUncalSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE_UNCALIBRATED)
    private val accelSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val magSensor = sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
    private val gameRotSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
    private val rotSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

    @Volatile private var recording = false
    @Volatile private var gyroWriter: BufferedCsvWriter? = null
    @Volatile private var gyroUncalWriter: BufferedCsvWriter? = null
    @Volatile private var accelWriter: BufferedCsvWriter? = null
    @Volatile private var magWriter: BufferedCsvWriter? = null
    @Volatile private var orientWriter: BufferedCsvWriter? = null

    // Live HUD metrics
    private var gyroCountWindow = 0
    private var lastRateCalcMs = 0L
    @Volatile private var currentGyroHz = 0
    @Volatile var lastGyroMs = 0L
        private set
    @Volatile private var currentPitchDeg = 0f
    @Volatile private var currentRollDeg = 0f
    @Volatile private var currentYawDeg = 0f
    @Volatile private var magSeen = false
    @Volatile private var cameraPitch = 0f
    @Volatile private var cameraLevel = 0f

    private val rotMatrix = FloatArray(9)
    private val eulerAngles = FloatArray(3)

    val hasGyro: Boolean get() = gyroSensor != null
    private val clocks = ConcurrentHashMap<Int, ClockBase>()
    val clockNames: String get() = clocks.values.map { it.name }.distinct().sorted().joinToString("+")

    fun startMonitoring() {
        if (thread != null) return
        clocks.clear()
        val ht = HandlerThread("ImuLoggerThread", Process.THREAD_PRIORITY_MORE_FAVORABLE)
        ht.start()
        thread = ht
        val h = Handler(ht.looper)
        handler = h
        lastRateCalcMs = SystemClock.elapsedRealtime()
        gyroCountWindow = 0

        listOfNotNull(
            gyroSensor,
            gyroUncalSensor,
            accelSensor,
            magSensor,
            gameRotSensor,
            rotSensor
        ).forEach { sensor ->
            sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_FASTEST, h)
        }
    }

    fun stopMonitoring() {
        stopRecording()
        sensorManager.unregisterListener(this)
        thread?.quitSafely()
        thread = null
        handler = null
    }

    fun startRecording(sessionDir: File) {
        gyroWriter = BufferedCsvWriter(
            File(sessionDir, "gyro.csv"),
            "sensor_timestamp_ns,elapsed_realtime_ns,wx_rad_s,wy_rad_s,wz_rad_s,accuracy"
        )
        if (gyroUncalSensor != null) {
            gyroUncalWriter = BufferedCsvWriter(
                File(sessionDir, "gyro_uncal.csv"),
                "sensor_timestamp_ns,elapsed_realtime_ns,wx_uncal_rad_s,wy_uncal_rad_s,wz_uncal_rad_s,bx_rad_s,by_rad_s,bz_rad_s,accuracy"
            )
        }
        accelWriter = BufferedCsvWriter(
            File(sessionDir, "accel.csv"),
            "sensor_timestamp_ns,elapsed_realtime_ns,ax_m_s2,ay_m_s2,az_m_s2,accuracy"
        )
        magWriter = BufferedCsvWriter(
            File(sessionDir, "mag.csv"),
            "sensor_timestamp_ns,elapsed_realtime_ns,mx_uT,my_uT,mz_uT,accuracy"
        )
        orientWriter = BufferedCsvWriter(
            File(sessionDir, "orientation.csv"),
            "sensor_timestamp_ns,elapsed_realtime_ns,source,qx,qy,qz,qw,roll_deg,pitch_deg,yaw_deg,heading_acc_rad,accuracy"
        )
        recording = true
    }

    fun stopRecording(): Map<String, Long> {
        recording = false
        val counts = linkedMapOf<String, Long>()
        gyroWriter?.let { counts["gyro_rows"] = it.rowCount; it.close() }
        gyroUncalWriter?.let { counts["gyro_uncal_rows"] = it.rowCount; it.close() }
        accelWriter?.let { counts["accel_rows"] = it.rowCount; it.close() }
        magWriter?.let { counts["mag_rows"] = it.rowCount; it.close() }
        orientWriter?.let { counts["orientation_rows"] = it.rowCount; it.close() }
        gyroWriter = null
        gyroUncalWriter = null
        accelWriter = null
        magWriter = null
        orientWriter = null
        return counts
    }

    fun hudSnapshot(): ImuHudSnapshot = ImuHudSnapshot(
        gyroHz = currentGyroHz,
        pitchDeg = currentPitchDeg,
        rollDeg = currentRollDeg,
        yawDeg = currentYawDeg,
        magValid = magSeen,
        cameraPitchDeg = cameraPitch,
        cameraLevelDeg = cameraLevel
    )

    fun sensorMetadataJson(): JSONArray {
        val arr = JSONArray()
        listOfNotNull(
            gyroSensor, gyroUncalSensor, accelSensor, magSensor, gameRotSensor, rotSensor
        ).forEach { s ->
            arr.put(JSONObject().apply {
                put("type", s.stringType)
                put("name", s.name)
                put("vendor", s.vendor)
                put("min_delay_us", s.minDelay)
                put("max_range", s.maximumRange.toDouble())
                put("resolution", s.resolution.toDouble())
            })
        }
        return arr
    }

    override fun onSensorChanged(event: SensorEvent) {
        val nowNs = SystemClock.elapsedRealtimeNanos()
        val tsNs = clocks.getOrPut(event.sensor.type) { ClockBase() }.toBoottime(event.timestamp, nowNs, System.nanoTime())
        val v = event.values

        when (event.sensor.type) {
            Sensor.TYPE_GYROSCOPE -> {
                gyroCountWindow++
                val nowMs = SystemClock.elapsedRealtime()
                lastGyroMs = nowMs
                val dt = nowMs - lastRateCalcMs
                if (dt >= 1000L) {
                    currentGyroHz = ((gyroCountWindow * 1000L) / dt).toInt()
                    gyroCountWindow = 0
                    lastRateCalcMs = nowMs
                }
                if (recording) {
                    gyroWriter?.writeLine(
                        String.format(
                            Locale.US, "%d,%d,%.7f,%.7f,%.7f,%d",
                            tsNs, nowNs, v[0], v[1], v[2], event.accuracy
                        )
                    )
                }
            }

            Sensor.TYPE_GYROSCOPE_UNCALIBRATED -> {
                if (recording && v.size >= 6) {
                    gyroUncalWriter?.writeLine(
                        String.format(
                            Locale.US, "%d,%d,%.7f,%.7f,%.7f,%.7f,%.7f,%.7f,%d",
                            tsNs, nowNs, v[0], v[1], v[2], v[3], v[4], v[5], event.accuracy
                        )
                    )
                }
            }

            Sensor.TYPE_ACCELEROMETER -> {
                if (recording) {
                    accelWriter?.writeLine(
                        String.format(
                            Locale.US, "%d,%d,%.6f,%.6f,%.6f,%d",
                            tsNs, nowNs, v[0], v[1], v[2], event.accuracy
                        )
                    )
                }
            }

            Sensor.TYPE_MAGNETIC_FIELD -> {
                magSeen = true
                if (recording) {
                    magWriter?.writeLine(
                        String.format(
                            Locale.US, "%d,%d,%.4f,%.4f,%.4f,%d",
                            tsNs, nowNs, v[0], v[1], v[2], event.accuracy
                        )
                    )
                }
            }

            Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_ROTATION_VECTOR -> {
                val qx = v[0]
                val qy = v[1]
                val qz = v[2]
                val qw = if (v.size >= 4) v[3] else {
                    val t = 1f - qx * qx - qy * qy - qz * qz
                    if (t > 0f) sqrt(t) else 0f
                }
                val headingAcc = if (v.size >= 5) v[4] else -1f

                SensorManager.getRotationMatrixFromVector(rotMatrix, v)
                SensorManager.getOrientation(rotMatrix, eulerAngles)
                val yawDeg = Math.toDegrees(eulerAngles[0].toDouble()).toFloat()
                val pitchDeg = Math.toDegrees(eulerAngles[1].toDouble()).toFloat()
                val rollDeg = Math.toDegrees(eulerAngles[2].toDouble()).toFloat()

                if (event.sensor.type == Sensor.TYPE_GAME_ROTATION_VECTOR || gameRotSensor == null) {
                    currentPitchDeg = pitchDeg
                    currentRollDeg = rollDeg
                    currentYawDeg = yawDeg
                    // Bottom row of the matrix is "up" in phone axes; the rear camera looks along -z.
                    val up = rotMatrix
                    cameraPitch = Math.toDegrees(asin((-up[8]).coerceIn(-1f, 1f)).toDouble()).toFloat()
                    val side = if (up[6] >= 0f) 1f else -1f
                    cameraLevel = Math.toDegrees(atan2(up[7] * side, abs(up[6])).toDouble()).toFloat()
                }

                if (recording) {
                    val src = if (event.sensor.type == Sensor.TYPE_GAME_ROTATION_VECTOR) "game" else "compass"
                    orientWriter?.writeLine(
                        String.format(
                            Locale.US, "%d,%d,%s,%.7f,%.7f,%.7f,%.7f,%.3f,%.3f,%.3f,%.5f,%d",
                            tsNs, nowNs, src, qx, qy, qz, qw,
                            rollDeg, pitchDeg, yawDeg, headingAcc, event.accuracy
                        )
                    )
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        // Accuracy is logged per-sample in each CSV row.
    }
}
