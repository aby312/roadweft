package com.tony.roadsurvey

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import kotlin.math.atan2
import kotlin.math.tan

/** Where a flat road lands in the picture, for a camera [heightM] above it. */
object RoadAim {
    /** Row relative to the picture centre, down positive, of the road [distanceM] ahead. [focal] in the same unit. */
    fun row(distanceM: Double, heightM: Double, pitchUpDeg: Double, focal: Double): Double =
        focal * tan(atan2(heightM, distanceM) + Math.toRadians(pitchUpDeg))
}

/** Distance lines on the preview, so the driver can see how near the road is visible above the bonnet. */
class RoadGuideView(context: Context, attrs: AttributeSet?) : View(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 2 * resources.displayMetrics.density
        textSize = 13 * resources.displayMetrics.density
    }
    private var rows = emptyList<Pair<Int, Float>>()

    /** [focal] in view pixels. */
    fun show(heightM: Double, pitchUpDeg: Double, focal: Double) {
        rows = DISTANCES.map { it to (height / 2 + RoadAim.row(it.toDouble(), heightM, pitchUpDeg, focal)).toFloat() }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        for ((d, y) in rows) {
            if (y < 0 || y > height) continue
            paint.color = if (d <= GOOD_M) Color.GREEN else Color.YELLOW
            canvas.drawLine(width * 0.3f, y, width * 0.7f, y, paint)
            canvas.drawText("$d m", width * 0.71f, y + paint.textSize / 3, paint)
        }
    }

    companion object {
        private val DISTANCES = listOf(3, 4, 5, 7, 10, 20)
        private const val GOOD_M = 5
    }
}
