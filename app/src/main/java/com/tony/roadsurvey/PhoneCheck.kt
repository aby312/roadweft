package com.tony.roadsurvey

import android.content.Context
import android.os.Build
import android.os.PowerManager
import org.json.JSONObject
import java.io.File
import java.util.Locale
import kotlin.math.abs

/** Judges a short recording, so somebody with an untested phone can see whether it is good enough. No positions. */
object PhoneCheck {
    const val SECONDS = 20

    private enum class Level { PASS, WARN, FAIL }

    class Report(val verdict: String, val text: String)

    fun evaluate(context: Context, dir: File, usedLabel: String): Report {
        val meta = JSONObject(File(dir, "session.json").readText())
        val cam = meta.getJSONObject("camera")
        val counts = meta.getJSONObject("counts")
        val out = mutableListOf<Pair<Level, String>>()
        fun add(level: Level, text: String) = out.add(level to text)
        fun n(v: Double, places: Int = 1) = String.format(Locale.US, "%.${places}f", v)

        // Video, and whether each video frame can be tied to a camera frame
        val sensorTs = column(File(dir, "frames.csv"), "sensor_timestamp_ns").sorted()
        val video = column(File(dir, "video_frames.csv"), "camera_pts_us").map { it * 1000 }
        val target = cam.getInt("target_fps")
        if (video.size < 30 || sensorTs.size < 30) {
            add(Level.FAIL, "Video: only ${video.size} frames recorded")
        } else {
            val seconds = (video.last() - video.first()) / 1e9
            val fps = (video.size - 1) / seconds
            val gapMs = video.zipWithNext { a, b -> b - a }.max() / 1e6
            add(
                if (fps < target * 0.7) Level.FAIL else if (fps < target * 0.95 || gapMs > 200) Level.WARN else Level.PASS,
                "Video: ${cam.getInt("video_width")}x${cam.getInt("video_height")} ${cam.getString("video_encoder").substringAfter('/')}, " +
                    "${n(fps)} of $target fps, longest gap ${n(gapMs, 0)} ms"
            )
            val offsets = listOf(0L, meta.getLong("boottime_minus_monotonic_ns"), cam.getLong("clock_offset_ns"))
            // With two lenses the video may carry either lens's time.
            val stamps = (sensorTs + column(File(dir, "wide_camera.csv"), "sensor_timestamp_ns")).sorted()
            val matched = offsets.maxOf { o -> video.count { near(stamps, it + o) } } / video.size.toDouble()
            add(if (matched > 0.95) Level.PASS else Level.FAIL, "Video matched to camera data: ${n(matched * 100, 0)} %")
        }
        cam.optJSONObject("wide")?.let { w ->
            val wide = column(File(dir, "wide_frames.csv"), "camera_pts_us")
            val fps = if (wide.size > 1) (wide.size - 1) * 1e6 / (wide.last() - wide.first()) else 0.0
            val ended = w.optString("ended_early")
            add(
                if (ended.isEmpty() && fps > target * 0.95) Level.PASS else Level.WARN,
                "Second lens: ${w.getInt("video_width")}x${w.getInt("video_height")}, ${n(fps)} of $target fps" +
                    if (ended.isEmpty()) "" else ", stopped: $ended"
            )
        }
        val clock = cam.getString("clock")
        add(
            if (clock == "unknown") Level.WARN else Level.PASS,
            "Camera clock: $clock" + if (clock == "unknown") ", lined up with GPS only roughly" else ""
        )
        if (cam.getInt("camera_restarts") > 0) add(Level.WARN, "Camera restarted ${cam.getInt("camera_restarts")} times")

        // Motion
        for ((file, name) in listOf("gyro" to "Gyro", "accel" to "Accelerometer")) {
            val ts = column(File(dir, "$file.csv"), "sensor_timestamp_ns")
            if (ts.size < 50) {
                add(Level.FAIL, "$name: none")
                continue
            }
            val hz = (ts.size - 1) * 1e9 / (ts.last() - ts.first())
            val gap = ts.zipWithNext { a, b -> b - a }.max() / 1e6
            val covers = sensorTs.isNotEmpty() && ts.first() < sensorTs.first() + 1_000_000_000L && ts.last() > sensorTs.last() - 1_000_000_000L
            add(
                if (!covers) Level.FAIL else if (hz < 90 || gap > 50) Level.WARN else Level.PASS,
                "$name: ${n(hz, 0)} Hz, longest gap ${n(gap, 0)} ms" + if (covers) "" else ", clock does not match the video"
            )
        }

        // GPS
        val fixes = column(File(dir, "gps.csv"), "fix_elapsed_realtime_ns").size
        val acc = column(File(dir, "gps.csv"), "horiz_acc_m").sorted()
        if (fixes < SECONDS / 2) {
            add(Level.WARN, "GPS: $fixes fixes. Repeat outside with a clear sky")
        } else {
            val med = acc.getOrNull(acc.size / 2) ?: 99L
            add(if (med > 10) Level.WARN else Level.PASS, "GPS: $fixes fixes, about $med m accuracy")
        }
        val raw = counts.optLong("gnss_raw_rows")
        val phase = counts.optLong("gnss_carrier_phase_rows")
        add(
            if (raw > 0 && phase > raw * 0.3) Level.PASS else Level.WARN,
            "Precise GPS (PPK): " + if (raw == 0L) "phone gives no raw data" else "carrier phase on ${phase * 100 / raw} % of signals"
        )

        // Stabilisation: only the twist clip can prove it
        val eis = cam.optLong("frames_with_eis_on") > 0
        add(if (eis && !KnownPhones.eisFlagIsWrong) Level.WARN else Level.PASS, "EIS reported: ${if (eis) "on" else "off"}")
        add(Level.PASS, "OIS: $usedLabel")

        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(context.packageName)) {
            add(Level.WARN, "Battery saver may stop long recordings: set this app to Unrestricted in the phone's battery settings")
        }

        val verdict = when {
            out.any { it.first == Level.FAIL } -> "NOT SUITABLE AS IT IS"
            out.any { it.first == Level.WARN } -> "USABLE, SEE WARNINGS"
            else -> "GOOD"
        }
        val text = buildString {
            appendLine("Bump Map phone check: $verdict")
            appendLine("${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}, app ${appVersion(context)}")
            appendLine("Lens: ${cam.getString("label")}, camera ${cam.getString("camera_id")}")
            appendLine()
            out.forEach { appendLine("${it.first}  ${it.second}") }
        }
        File(dir, "phone_check.txt").writeText(text)
        return Report(verdict, text)
    }

    fun appVersion(context: Context): String =
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"

    private fun near(sorted: List<Long>, t: Long): Boolean {
        val i = sorted.binarySearch(t).let { if (it < 0) -it - 1 else it }
        return listOf(i - 1, i).any { it in sorted.indices && abs(sorted[it] - t) < 2_000_000L }
    }

    /** A numeric CSV column; decimals are cut. */
    private fun column(file: File, name: String): List<Long> {
        if (!file.exists()) return emptyList()
        return file.useLines { lines ->
            val it = lines.iterator()
            val i = if (it.hasNext()) it.next().split(',').indexOf(name) else -1
            if (i < 0) emptyList() else it.asSequence().mapNotNull { l -> l.split(',').getOrNull(i)?.toDoubleOrLong() }.toList()
        }
    }

    private fun String.toDoubleOrLong(): Long? = toLongOrNull() ?: toDoubleOrNull()?.toLong()
}

/** Phones whose own flags were measured to be wrong. */
object KnownPhones {
    private val oneplus13R = Build.MODEL == "CPH2645"
    val eisFlagIsWrong = oneplus13R
    val mainLensOisStuckOn = oneplus13R

    /** 0 dioptres is blurred at every distance on this lens; autofocus on a day of driving sat around this value. */
    val mainLensFarFocus: Float? = if (oneplus13R) 0.9f else null
}
