package com.tony.roadsurvey

import android.annotation.SuppressLint
import android.content.Context
import android.location.GnssMeasurement
import android.location.GnssMeasurementRequest
import android.location.GnssMeasurementsEvent
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import java.io.File
import java.util.Locale

data class GnssHudSnapshot(
    val hasFix: Boolean,
    val latDeg: Double,
    val lonDeg: Double,
    val altWgs84M: Double,
    val altMslM: Double?,
    val horizAccM: Float,
    val speedMps: Float,
    val bearingDeg: Float,
    val satsUsed: Int,
    val satsInView: Int,
    val l5SatsUsed: Int,
    val fixAgeMs: Long,
    val rawMeasurementsCount: Long,
    val carrierPhaseSignals: Int
)

class GnssLogger(context: Context) {

    private val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    @Volatile private var monitoring = false
    @Volatile private var recording = false
    @Volatile private var logRawEnabled = true

    @Volatile private var gpsWriter: BufferedCsvWriter? = null
    @Volatile private var fusedWriter: BufferedCsvWriter? = null
    @Volatile private var rawWriter: BufferedCsvWriter? = null

    // Live HUD state
    @Volatile private var lastGpsLocation: Location? = null
    @Volatile private var lastFixWallElapsedMs: Long = 0L
    @Volatile private var satsUsed: Int = 0
    @Volatile private var satsInView: Int = 0
    @Volatile private var l5SatsUsed: Int = 0
    @Volatile private var rawCount: Long = 0L
    @Volatile private var carrierPhaseSats = 0
    @Volatile private var carrierPhaseRows = 0L

    private val gpsListener = LocationListener { loc ->
        val nowNs = SystemClock.elapsedRealtimeNanos()
        val nowUtc = System.currentTimeMillis()
        lastGpsLocation = loc
        lastFixWallElapsedMs = SystemClock.elapsedRealtime()
        if (recording) {
            gpsWriter?.writeLine(formatLocationRow(loc, nowNs, nowUtc))
        }
    }

    private val fusedListener = LocationListener { loc ->
        val nowNs = SystemClock.elapsedRealtimeNanos()
        val nowUtc = System.currentTimeMillis()
        if (recording) {
            fusedWriter?.writeLine(formatLocationRow(loc, nowNs, nowUtc))
        }
    }

    private val gnssStatusCallback = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(status: GnssStatus) {
            var used = 0
            var l5Used = 0
            val total = status.satelliteCount
            for (i in 0 until total) {
                if (status.usedInFix(i)) {
                    used++
                    if (status.hasCarrierFrequencyHz(i)) {
                        val freqMhz = status.getCarrierFrequencyHz(i) / 1e6f
                        // L5 / E5a / B2a dual-frequency band (~1164 - 1189 MHz)
                        if (freqMhz in 1150f..1210f) {
                            l5Used++
                        }
                    }
                }
            }
            satsUsed = used
            satsInView = total
            l5SatsUsed = l5Used
        }
    }

    private val gnssMeasurementsCallback = object : GnssMeasurementsEvent.Callback() {
        override fun onGnssMeasurementsReceived(event: GnssMeasurementsEvent) {
            val clock = event.clock
            carrierPhaseSats = event.measurements.count {
                it.accumulatedDeltaRangeState and GnssMeasurement.ADR_STATE_VALID != 0
            }
            if (!recording || !logRawEnabled) return
            val writer = rawWriter ?: return
            carrierPhaseRows += carrierPhaseSats
            val utcMs = System.currentTimeMillis()
            val chipsetElapsedNs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                clock.hasElapsedRealtimeNanos()
            ) {
                clock.elapsedRealtimeNanos.toString()
            } else {
                SystemClock.elapsedRealtimeNanos().toString()
            }

            for (m in event.measurements) {
                writer.writeLine(formatRawGnssRow(utcMs, clock, m, chipsetElapsedNs))
                rawCount++
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun startMonitoring() {
        if (monitoring) return
        val ht = HandlerThread("GnssLoggerThread")
        ht.start()
        thread = ht
        val h = Handler(ht.looper)
        handler = h
        monitoring = true

        try {
            // Registering while location is switched off is fine: fixes start when it is switched on.
            locationManager.requestLocationUpdates(
                LocationManager.GPS_PROVIDER,
                0L,
                0f,
                gpsListener,
                ht.looper
            )
        } catch (_: Throwable) {
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                locationManager.requestLocationUpdates(
                    LocationManager.FUSED_PROVIDER,
                    0L,
                    0f,
                    fusedListener,
                    ht.looper
                )
            } catch (_: Throwable) {
            }
        }

        try {
            locationManager.registerGnssStatusCallback(gnssStatusCallback, h)
        } catch (_: Throwable) {
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                // Without full tracking the receiver sleeps between fixes, its clock resets every second and
                // there is no carrier phase, so PPK is impossible.
                locationManager.registerGnssMeasurementsCallback(
                    GnssMeasurementRequest.Builder().setFullTracking(true).build(),
                    { h.post(it) },
                    gnssMeasurementsCallback
                )
            } else {
                locationManager.registerGnssMeasurementsCallback(gnssMeasurementsCallback, h)
            }
        } catch (_: Throwable) {
        }
    }

    fun stopMonitoring() {
        stopRecording()
        if (!monitoring) return
        monitoring = false
        try {
            locationManager.removeUpdates(gpsListener)
        } catch (_: Throwable) {
        }
        try {
            locationManager.removeUpdates(fusedListener)
        } catch (_: Throwable) {
        }
        try {
            locationManager.unregisterGnssStatusCallback(gnssStatusCallback)
        } catch (_: Throwable) {
        }
        try {
            locationManager.unregisterGnssMeasurementsCallback(gnssMeasurementsCallback)
        } catch (_: Throwable) {
        }
        thread?.quitSafely()
        thread = null
        handler = null
    }

    fun startRecording(sessionDir: File, logRawGnss: Boolean) {
        logRawEnabled = logRawGnss
        rawCount = 0L
        carrierPhaseRows = 0L

        gpsWriter = BufferedCsvWriter(
            File(sessionDir, "gps.csv"),
            GPS_CSV_HEADER
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            fusedWriter = BufferedCsvWriter(
                File(sessionDir, "gps_fused.csv"),
                GPS_CSV_HEADER
            )
        }
        if (logRawGnss) {
            rawWriter = BufferedCsvWriter(
                File(sessionDir, "gnss_raw.csv"),
                RAW_GNSS_HEADER,
                flushIntervalMs = 2000L
            )
        }
        recording = true
    }

    fun stopRecording(): Map<String, Long> {
        recording = false
        val counts = linkedMapOf<String, Long>()
        gpsWriter?.let { counts["gps_rows"] = it.rowCount; it.close() }
        fusedWriter?.let { counts["gps_fused_rows"] = it.rowCount; it.close() }
        rawWriter?.let { counts["gnss_raw_rows"] = it.rowCount; it.close() }
        counts["gnss_carrier_phase_rows"] = carrierPhaseRows
        gpsWriter = null
        fusedWriter = null
        rawWriter = null
        return counts
    }

    fun hudSnapshot(): GnssHudSnapshot {
        val loc = lastGpsLocation
        val ageMs = if (lastFixWallElapsedMs > 0L) {
            SystemClock.elapsedRealtime() - lastFixWallElapsedMs
        } else {
            Long.MAX_VALUE
        }
        val msl = if (loc != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && loc.hasMslAltitude()) {
            loc.mslAltitudeMeters
        } else {
            null
        }
        return GnssHudSnapshot(
            hasFix = loc != null && ageMs < 5000L,
            latDeg = loc?.latitude ?: Double.NaN,
            lonDeg = loc?.longitude ?: Double.NaN,
            altWgs84M = loc?.altitude ?: Double.NaN,
            altMslM = msl,
            horizAccM = loc?.accuracy ?: Float.NaN,
            speedMps = if (loc?.hasSpeed() == true) loc.speed else 0f,
            bearingDeg = if (loc?.hasBearing() == true) loc.bearing else Float.NaN,
            satsUsed = satsUsed,
            satsInView = satsInView,
            l5SatsUsed = l5SatsUsed,
            fixAgeMs = ageMs,
            rawMeasurementsCount = rawCount,
            carrierPhaseSignals = carrierPhaseSats
        )
    }

    private fun formatLocationRow(loc: Location, callbackElapsedNs: Long, callbackUtcMs: Long): String {
        val altWgs = if (loc.hasAltitude()) String.format(Locale.US, "%.4f", loc.altitude) else ""
        val altMsl = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && loc.hasMslAltitude()) {
            String.format(Locale.US, "%.4f", loc.mslAltitudeMeters)
        } else {
            ""
        }
        val speed = if (loc.hasSpeed()) String.format(Locale.US, "%.4f", loc.speed) else ""
        val speedAcc = if (loc.hasSpeedAccuracy()) String.format(Locale.US, "%.4f", loc.speedAccuracyMetersPerSecond) else ""
        val bearing = if (loc.hasBearing()) String.format(Locale.US, "%.4f", loc.bearing) else ""
        val bearingAcc = if (loc.hasBearingAccuracy()) String.format(Locale.US, "%.4f", loc.bearingAccuracyDegrees) else ""
        val hAcc = if (loc.hasAccuracy()) String.format(Locale.US, "%.3f", loc.accuracy) else ""
        val vAcc = if (loc.hasVerticalAccuracy()) String.format(Locale.US, "%.3f", loc.verticalAccuracyMeters) else ""

        return String.format(
            Locale.US,
            "%d,%d,%d,%d,%.9f,%.9f,%s,%s,%s,%s,%s,%s,%s,%s,%d,%d,%d",
            callbackElapsedNs,
            loc.elapsedRealtimeNanos,
            callbackUtcMs,
            loc.time,
            loc.latitude,
            loc.longitude,
            altWgs,
            altMsl,
            speed,
            speedAcc,
            bearing,
            bearingAcc,
            hAcc,
            vAcc,
            satsUsed,
            satsInView,
            l5SatsUsed
        )
    }

    private fun formatRawGnssRow(
        utcMs: Long,
        clock: android.location.GnssClock,
        m: GnssMeasurement,
        chipsetElapsedNs: String
    ): String {
        val sb = StringBuilder(256)
        sb.append("Raw,").append(utcMs).append(',')
        sb.append(clock.timeNanos).append(',')
        sb.append(if (clock.hasLeapSecond()) clock.leapSecond else "").append(',')
        sb.append(if (clock.hasTimeUncertaintyNanos()) clock.timeUncertaintyNanos else "").append(',')
        sb.append(if (clock.hasFullBiasNanos()) clock.fullBiasNanos else "").append(',')
        sb.append(if (clock.hasBiasNanos()) clock.biasNanos else "").append(',')
        sb.append(if (clock.hasBiasUncertaintyNanos()) clock.biasUncertaintyNanos else "").append(',')
        sb.append(if (clock.hasDriftNanosPerSecond()) clock.driftNanosPerSecond else "").append(',')
        sb.append(if (clock.hasDriftUncertaintyNanosPerSecond()) clock.driftUncertaintyNanosPerSecond else "").append(',')
        sb.append(clock.hardwareClockDiscontinuityCount).append(',')
        sb.append(m.svid).append(',')
        sb.append(m.timeOffsetNanos).append(',')
        sb.append(m.state).append(',')
        sb.append(m.receivedSvTimeNanos).append(',')
        sb.append(m.receivedSvTimeUncertaintyNanos).append(',')
        sb.append(m.cn0DbHz).append(',')
        sb.append(m.pseudorangeRateMetersPerSecond).append(',')
        sb.append(m.pseudorangeRateUncertaintyMetersPerSecond).append(',')
        sb.append(m.accumulatedDeltaRangeState).append(',')
        sb.append(m.accumulatedDeltaRangeMeters).append(',')
        sb.append(m.accumulatedDeltaRangeUncertaintyMeters).append(',')
        sb.append(if (m.hasCarrierFrequencyHz()) m.carrierFrequencyHz else "").append(',')
        sb.append("").append(',') // deprecated CarrierCycles
        sb.append("").append(',') // deprecated CarrierPhase
        sb.append("").append(',') // deprecated CarrierPhaseUncertainty
        sb.append(m.multipathIndicator).append(',')
        sb.append(if (m.hasSnrInDb()) m.snrInDb else "").append(',')
        sb.append(m.constellationType).append(',')
        sb.append(if (m.hasAutomaticGainControlLevelDb()) m.automaticGainControlLevelDb else "").append(',')
        sb.append(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && m.hasBasebandCn0DbHz()) m.basebandCn0DbHz else ""
        ).append(',')
        sb.append(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && m.hasFullInterSignalBiasNanos()) m.fullInterSignalBiasNanos else ""
        ).append(',')
        sb.append(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && m.hasFullInterSignalBiasUncertaintyNanos()) m.fullInterSignalBiasUncertaintyNanos else ""
        ).append(',')
        sb.append(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && m.hasSatelliteInterSignalBiasNanos()) m.satelliteInterSignalBiasNanos else ""
        ).append(',')
        sb.append(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && m.hasSatelliteInterSignalBiasUncertaintyNanos()) m.satelliteInterSignalBiasUncertaintyNanos else ""
        ).append(',')
        sb.append(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && m.hasCodeType()) m.codeType else ""
        ).append(',')
        sb.append(chipsetElapsedNs)
        return sb.toString()
    }

    companion object {
        private const val GPS_CSV_HEADER =
            "elapsed_realtime_ns,fix_elapsed_realtime_ns,utc_ms,fix_utc_ms,lat_deg,lon_deg,alt_wgs84_m,alt_msl_m,speed_mps,speed_acc_mps,bearing_deg,bearing_acc_deg,horiz_acc_m,vert_acc_m,satellites_used,satellites_in_view,l5_satellites_used"

        // Standard Google GnssLogger header for direct compatibility with RINEX / PPK tools
        private const val RAW_GNSS_HEADER =
            "# Raw,utcTimeMillis,TimeNanos,LeapSecond,TimeUncertaintyNanos,FullBiasNanos,BiasNanos,BiasUncertaintyNanos,DriftNanosPerSecond,DriftUncertaintyNanosPerSecond,HardwareClockDiscontinuityCount,Svid,TimeOffsetNanos,State,ReceivedSvTimeNanos,ReceivedSvTimeUncertaintyNanos,Cn0DbHz,PseudorangeRateMetersPerSecond,PseudorangeRateUncertaintyMetersPerSecond,AccumulatedDeltaRangeState,AccumulatedDeltaRangeMeters,AccumulatedDeltaRangeUncertaintyMeters,CarrierFrequencyHz,CarrierCycles,CarrierPhase,CarrierPhaseUncertainty,MultipathIndicator,SnrInDb,ConstellationType,AgcDb,BasebandCn0DbHz,FullInterSignalBiasNanos,FullInterSignalBiasUncertaintyNanos,SatelliteInterSignalBiasNanos,SatelliteInterSignalBiasUncertaintyNanos,CodeType,ChipsetElapsedRealtimeNanos"
    }
}
