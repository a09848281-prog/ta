package jp.a09848281.offline3dscan

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import com.google.ar.core.Pose
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min

/**
 * Directional observation tracker.
 * This map records which viewing directions have been revisited; it is NOT a per-surface
 * depth/mesh completeness map. On Galaxy A22, ARCore Depth API is not listed as supported.
 */
class CoverageTracker {
    private val visits = IntArray(COLUMNS * ROWS)
    private var originYaw: Float? = null
    private var originPitch: Float? = null
    private var previousCell = -1
    private var lastYaw = Float.NaN
    private var lastPitch = Float.NaN

    @Synchronized
    fun reset() {
        visits.fill(0)
        originYaw = null
        originPitch = null
        previousCell = -1
        lastYaw = Float.NaN
        lastPitch = Float.NaN
    }

    @Synchronized
    fun observe(pose: Pose) {
        val forward = pose.rotateVector(floatArrayOf(0f, 0f, -1f))
        val yaw = Math.toDegrees(atan2(forward[0].toDouble(), -forward[2].toDouble())).toFloat()
        val pitch = Math.toDegrees(asin(forward[1].coerceIn(-1f, 1f).toDouble())).toFloat()

        if (originYaw == null) {
            originYaw = yaw
            originPitch = pitch
        }

        val relativeYaw = normalizeDegrees(yaw - (originYaw ?: yaw))
        val relativePitch = pitch - (originPitch ?: pitch)
        val col = (relativeYaw / 360f * COLUMNS).toInt().coerceIn(0, COLUMNS - 1)
        val normalizedPitch = ((relativePitch + PITCH_RANGE) / (PITCH_RANGE * 2f)).coerceIn(0f, 0.9999f)
        val row = (normalizedPitch * ROWS).toInt().coerceIn(0, ROWS - 1)
        val cell = row * COLUMNS + col

        val movedEnough = lastYaw.isNaN() ||
            angularDistance(yaw, lastYaw) >= 4f ||
            kotlin.math.abs(pitch - lastPitch) >= 4f

        if (cell != previousCell && movedEnough) {
            visits[cell] = min(MAX_VISITS, visits[cell] + 1)
            previousCell = cell
        }
        lastYaw = yaw
        lastPitch = pitch
    }

    @Synchronized
    fun snapshot(): CoverageSnapshot {
        val copy = visits.copyOf()
        val completed = copy.count { it >= COMPLETE_VISITS }
        val seen = copy.count { it > 0 }
        return CoverageSnapshot(
            columns = COLUMNS,
            rows = ROWS,
            visits = copy,
            completedPercent = (completed * 100f / copy.size).toInt(),
            observedPercent = (seen * 100f / copy.size).toInt(),
            activeCell = previousCell
        )
    }

    private fun normalizeDegrees(degrees: Float): Float {
        var value = degrees % 360f
        if (value < 0f) value += 360f
        return value
    }

    private fun angularDistance(a: Float, b: Float): Float {
        val d = kotlin.math.abs(normalizeDegrees(a) - normalizeDegrees(b))
        return min(d, 360f - d)
    }

    companion object {
        const val COLUMNS = 24
        const val ROWS = 8
        private const val PITCH_RANGE = 55f
        private const val MAX_VISITS = 2
        private const val COMPLETE_VISITS = 2
    }
}

data class CoverageSnapshot(
    val columns: Int,
    val rows: Int,
    val visits: IntArray,
    val completedPercent: Int,
    val observedPercent: Int,
    val activeCell: Int
) {
    fun toJson(): String {
        return """{"columns":$columns,"rows":$rows,"completedPercent":$completedPercent,"observedPercent":$observedPercent,"visits":[${visits.joinToString(",")}]}"""
    }
}

/** White translucent directional map. Unvisited sectors have red diagonal hatching. */
class CoverageOverlayView(context: Context) : View(context) {
    @Volatile private var state = CoverageSnapshot(
        CoverageTracker.COLUMNS,
        CoverageTracker.ROWS,
        IntArray(CoverageTracker.COLUMNS * CoverageTracker.ROWS),
        0,
        0,
        -1
    )

    private val panelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(232, 255, 255, 255) }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(218, 222, 228)
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(32, 38, 46)
        textSize = dp(11f)
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
    }
    private val smallTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(82, 90, 100)
        textSize = dp(8f)
    }
    private val hatchPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(220, 48, 48)
        strokeWidth = dp(1.35f)
    }
    private val completePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(47, 170, 103) }
    private val partialPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 207, 89) }
    private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(30, 105, 220)
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
    }
    private val tilePath = Path()

    fun update(snapshot: CoverageSnapshot) {
        state = snapshot.copy(visits = snapshot.visits.copyOf())
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val snap = state
        val pad = dp(8f)
        val panelLeft = pad
        val panelTop = pad
        val panelRight = width - pad
        val panelBottom = height - pad
        val radius = dp(9f)

        canvas.drawRoundRect(panelLeft, panelTop, panelRight, panelBottom, radius, radius, panelPaint)
        canvas.drawRoundRect(panelLeft, panelTop, panelRight, panelBottom, radius, radius, borderPaint)

        val titleBaseline = panelTop + dp(15f)
        canvas.drawText("撮影方向カバー", panelLeft + dp(8f), titleBaseline, textPaint)
        val percent = "${snap.completedPercent}% 完了"
        val percentWidth = textPaint.measureText(percent)
        canvas.drawText(percent, panelRight - dp(8f) - percentWidth, titleBaseline, textPaint)

        val gridLeft = panelLeft + dp(8f)
        val gridTop = titleBaseline + dp(7f)
        val gridWidth = panelRight - panelLeft - dp(16f)
        val gridHeight = dp(65f)
        val gap = dp(1.2f)
        val cellWidth = (gridWidth - gap * (snap.columns - 1)) / snap.columns
        val cellHeight = (gridHeight - gap * (snap.rows - 1)) / snap.rows

        for (row in 0 until snap.rows) {
            for (col in 0 until snap.columns) {
                val index = row * snap.columns + col
                val left = gridLeft + col * (cellWidth + gap)
                val top = gridTop + row * (cellHeight + gap)
                val right = left + cellWidth
                val bottom = top + cellHeight
                when (snap.visits.getOrElse(index) { 0 }) {
                    0 -> {
                        canvas.drawRect(left, top, right, bottom, panelPaint)
                        canvas.drawRect(left, top, right, bottom, hatchPaint)
                        canvas.save()
                        canvas.clipRect(left, top, right, bottom)
                        var x = left - cellHeight
                        while (x < right + cellHeight) {
                            canvas.drawLine(x, bottom, x + cellHeight, top, hatchPaint)
                            x += dp(4f)
                        }
                        canvas.restore()
                    }
                    1 -> canvas.drawRect(left, top, right, bottom, partialPaint)
                    else -> canvas.drawRect(left, top, right, bottom, completePaint)
                }
                if (index == snap.activeCell) canvas.drawRect(left, top, right, bottom, activePaint)
            }
        }

        val legendY = panelBottom - dp(5f)
        val legendText = "赤斜線: 未観測方向   黄: 1回   緑: 再観測"
        canvas.drawText(legendText, panelLeft + dp(8f), legendY, smallTextPaint)
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density
}
