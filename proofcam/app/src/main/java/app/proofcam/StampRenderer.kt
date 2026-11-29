package app.proofcam

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import androidx.core.graphics.PathParser
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/** Everything printed on a photo, captured at the moment the shutter is pressed. */
data class StampData(
    val timeMillis: Long,
    val address: String?,
    val lat: Double?,
    val lng: Double?,
    val accuracyM: Float?,
    /** Text shown instead of the address when there is no fix yet. */
    val noLocationText: String = "Không có định vị",
)

/**
 * Draws the time / date / address block in the bottom-left corner.
 * All sizes are relative to the image's short side, so the live overlay and the
 * saved photo look identical whatever their pixel size.
 */
object StampRenderer {

    private const val ACCENT = 0xFFFFC531.toInt()
    private val PIN_PATH: Path = PathParser.createPathFromPathData(
        "M12,2C8.13,2 5,5.13 5,9c0,5.25 7,13 7,13s7,-7.75 7,-13c0,-3.87 -3.13,-7 -7,-7z" +
            "M12,11.5c-1.38,0 -2.5,-1.12 -2.5,-2.5s1.12,-2.5 2.5,-2.5 2.5,1.12 2.5,2.5 -1.12,2.5 -2.5,2.5z"
    )

    private val WEEKDAYS = arrayOf(
        "", "Chủ nhật", "Thứ hai", "Thứ ba", "Thứ tư", "Thứ năm", "Thứ sáu", "Thứ bảy"
    )

    fun weekday(millis: Long): String =
        WEEKDAYS[Calendar.getInstance().apply { timeInMillis = millis }.get(Calendar.DAY_OF_WEEK)]

    fun coordsText(d: StampData): String? {
        if (d.lat == null || d.lng == null) return null
        val base = String.format(Locale.US, "%.5f, %.5f", d.lat, d.lng)
        return if (d.accuracyM != null) "$base  ·  ±${d.accuracyM.toInt()} m" else base
    }

    fun draw(canvas: Canvas, width: Int, height: Int, d: StampData) {
        val u = minOf(width, height).toFloat()
        val pad = 0.05f * u
        val shadowR = 0.008f * u
        val shadowC = 0x73000000

        val timePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 0.155f * u
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            letterSpacing = -0.02f
            setShadowLayer(shadowR, 0f, shadowR / 3, shadowC)
        }
        val datePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 0.048f * u
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setShadowLayer(shadowR, 0f, shadowR / 3, shadowC)
        }
        val dayPaint = TextPaint(datePaint).apply {
            color = 0xE6FFFFFF.toInt()
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        }
        val addrPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 0.043f * u
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            setShadowLayer(shadowR, 0f, shadowR / 3, shadowC)
        }
        val coordPaint = TextPaint(addrPaint).apply {
            color = 0xCCFFFFFF.toInt()
            textSize = 0.031f * u
        }

        val timeText = SimpleDateFormat("HH:mm", Locale.US).format(d.timeMillis)
        val dateText = SimpleDateFormat("dd/MM/yyyy", Locale.US).format(d.timeMillis)
        val dayText = weekday(d.timeMillis)
        // Offline: no street name, so the coordinates take the address line.
        val coordLine = coordsText(d)
        val addrText = d.address ?: coordLine ?: d.noLocationText
        val coords = if (d.address != null) coordLine else null

        // --- measure, bottom-up ---
        val iconSize = addrPaint.textSize * 1.05f
        val iconGap = 0.018f * u
        val textW = (width - 2 * pad - iconSize - iconGap).toInt().coerceAtLeast(1)

        val addrLayout = addrText?.let {
            StaticLayout.Builder.obtain(it, 0, it.length, addrPaint, textW)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(0f, 1.08f)
                .setIncludePad(false)
                .setMaxLines(2)
                .setEllipsize(TextUtils.TruncateAt.END)
                .build()
        }
        val coordFm = coordPaint.fontMetrics
        val coordH = if (coords != null) coordFm.descent - coordFm.ascent else 0f
        val lineGap = 0.014f * u

        var y = height - pad
        val coordBaseline = y - coordFm.descent
        if (coords != null) y -= coordH + lineGap

        val addrTop = if (addrLayout != null) y - addrLayout.height else y
        if (addrLayout != null) y = addrTop - 0.022f * u

        // Time block: big HH:mm | bar | date over weekday
        val tfm = timePaint.fontMetrics
        // Use cap height (digits) rather than full ascent so the bar hugs the numerals.
        val capH = -tfm.ascent * 0.72f
        val timeBaseline = y
        val blockTop = timeBaseline - capH

        // --- background scrim, only as tall as needed ---
        val scrimTop = (blockTop - 1.6f * pad).coerceAtLeast(0f)
        val scrim = Paint().apply {
            shader = LinearGradient(
                0f, scrimTop, 0f, height.toFloat(),
                intArrayOf(0x00000000, 0x40000000, 0x8C000000.toInt()),
                floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP
            )
        }
        canvas.drawRect(0f, scrimTop, width.toFloat(), height.toFloat(), scrim)

        // --- draw time block ---
        val x0 = pad
        canvas.drawText(timeText, x0, timeBaseline, timePaint)
        val timeW = timePaint.measureText(timeText)

        val barX = x0 + timeW + 0.035f * u
        val barW = 0.009f * u
        val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ACCENT }
        canvas.drawRoundRect(
            RectF(barX, blockTop, barX + barW, timeBaseline), barW / 2, barW / 2, barPaint
        )

        val colX = barX + barW + 0.03f * u
        val dfm = datePaint.fontMetrics
        canvas.drawText(dateText, colX, blockTop - dfm.ascent * 0.86f, datePaint)
        canvas.drawText(dayText, colX, timeBaseline, dayPaint)

        // --- address with pin ---
        if (addrLayout != null) {
            val firstLineCenter = addrTop + (addrLayout.getLineBottom(0) - addrLayout.getLineTop(0)) / 2f
            drawPin(canvas, x0, firstLineCenter - iconSize / 2, iconSize, shadowR)
            canvas.save()
            canvas.translate(x0 + iconSize + iconGap, addrTop)
            addrLayout.draw(canvas)
            canvas.restore()
        }

        // --- coordinates ---
        if (coords != null) {
            canvas.drawText(coords, x0 + iconSize + iconGap, coordBaseline, coordPaint)
        }
    }

    private fun drawPin(canvas: Canvas, x: Float, y: Float, size: Float, shadowR: Float) {
        val p = Path(PIN_PATH).apply {
            fillType = Path.FillType.EVEN_ODD
            transform(Matrix().apply { setScale(size / 24f, size / 24f); postTranslate(x, y) })
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ACCENT
            setShadowLayer(shadowR, 0f, shadowR / 3, 0x73000000)
        }
        canvas.drawPath(p, paint)
    }
}
