package app.proofcam

import android.content.Context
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
import androidx.core.content.res.ResourcesCompat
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
    /** Videos show a running HH:mm:ss clock. */
    val showSeconds: Boolean = false,
)

/**
 * Compact two-line stamp in the bottom-left corner:
 *
 *   (clock) 15:53 | (calendar) 29/11/2026 |
 *   (pin)   Đ. số 4, Cẩm Thành, Quảng Ngãi
 *
 * Sizes are relative to the image's short side, so the live overlay and the saved
 * photo look identical whatever their pixel size or orientation.
 */
object StampRenderer {

    const val ACCENT = 0xFF102F55.toInt() // navy

    /** Horizontal squeeze on top of the condensed face: taller, narrower text like Timemark. */
    private const val SQUEEZE = 0.8f

    enum class Style {
        /** (clock) HH:mm | (calendar) date |  over  (pin) address. */
        COMPACT,
        /** COMPACT squeezed harder, address wraps sooner. */
        NARROW,
        /** Big time, navy bar, date over weekday beside it, address below (Timemark-like block). */
        CLASSIC,
    }

    @Volatile var style: Style = Style.CLASSIC

    // Condensed (tall, narrow) faces keep the stamp compact. Bundled so every phone renders alike.
    private var boldFace: Typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
    private var mediumFace: Typeface = Typeface.create("sans-serif-condensed", Typeface.NORMAL)

    fun init(ctx: Context) {
        try {
            ResourcesCompat.getFont(ctx, R.font.roboto_condensed_medium)?.let { boldFace = it }
            ResourcesCompat.getFont(ctx, R.font.roboto_condensed_regular)?.let { mediumFace = it }
        } catch (_: Exception) { }
    }

    private fun path(d: String): Path = PathParser.createPathFromPathData(d)

    private val PIN = path(
        "M12,2C8.13,2 5,5.13 5,9c0,5.25 7,13 7,13s7,-7.75 7,-13c0,-3.87 -3.13,-7 -7,-7z"
    )
    private val PIN_HOLE = path(
        "M12,11.5c-1.38,0 -2.5,-1.12 -2.5,-2.5s1.12,-2.5 2.5,-2.5 2.5,1.12 2.5,2.5 -1.12,2.5 -2.5,2.5z"
    )
    private val CLOCK = path(
        "M11.99,2C6.47,2 2,6.48 2,12s4.47,10 9.99,10C17.52,22 22,17.52 22,12S17.52,2 11.99,2z" +
            "M12,20c-4.42,0 -8,-3.58 -8,-8s3.58,-8 8,-8 8,3.58 8,8 -3.58,8 -8,8z" +
            "M12.5,7H11v6l5.25,3.15 0.75,-1.23 -4.5,-2.67z"
    )
    private val CALENDAR = path(
        "M19,4h-1V2h-2v2H8V2H6v2H5C3.89,4 3.01,4.9 3.01,6L3,20c0,1.1 0.89,2 2,2h14c1.1,0 2,-0.9 2,-2V6" +
            "C21,4.9 20.1,4 19,4zM19,20H5V10h14V20zM9,14H7v-2h2V14zM13,14h-2v-2h2V14zM17,14h-2v-2h2V14z" +
            "M9,18H7v-2h2V18zM13,18h-2v-2h2V18zM17,18h-2v-2h2V18z"
    )

    private val WEEKDAYS = arrayOf(
        "", "Chủ nhật", "Thứ hai", "Thứ ba", "Thứ tư", "Thứ năm", "Thứ sáu", "Thứ bảy"
    )

    fun weekday(millis: Long): String =
        WEEKDAYS[Calendar.getInstance().apply { timeInMillis = millis }.get(Calendar.DAY_OF_WEEK)]

    fun coordsText(d: StampData): String? {
        if (d.lat == null || d.lng == null) return null
        return String.format(Locale.US, "%.5f, %.5f", d.lat, d.lng)
    }

    fun draw(canvas: Canvas, width: Int, height: Int, d: StampData, style: Style = this.style) {
        if (style == Style.CLASSIC) return drawClassic(canvas, width, height, d)
        val narrow = style == Style.NARROW
        val sq = if (narrow) 0.7f else SQUEEZE
        val k = if (narrow) 1.08f else 1f
        val u0 = minOf(width, height).toFloat()
        val u = u0 * k
        val padX = 0.045f * u
        val padBottom = 0.055f * u
        val shadowR = 0.006f * u
        val shadowC = 0x8C000000.toInt()

        val timePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 0.078f * u
            textScaleX = sq
            typeface = boldFace
            setShadowLayer(shadowR, 0f, shadowR / 3, shadowC)
        }
        val datePaint = TextPaint(timePaint).apply {
            textSize = 0.058f * u
            typeface = mediumFace
        }
        val addrPaint = TextPaint(datePaint).apply {
            textSize = 0.05f * u
        }
        val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            setShadowLayer(shadowR, 0f, shadowR / 3, shadowC)
        }
        // Navy marks get a soft light halo so they stay visible on dark scenes.
        val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ACCENT
            setShadowLayer(shadowR * 1.2f, 0f, 0f, 0xB3FFFFFF.toInt())
        }

        val timeText = SimpleDateFormat(if (d.showSeconds) "HH:mm:ss" else "HH:mm", Locale.US).format(d.timeMillis)
        val dateText = SimpleDateFormat("dd/MM/yyyy", Locale.US).format(d.timeMillis)
        // Offline: no street name, so the coordinates take the address line.
        val addrText = keepPlacesWhole(d.address ?: coordsText(d) ?: d.noLocationText)

        // --- measure ---
        val iconSize = 0.05f * u
        val gap = 0.014f * u
        val textX = padX + iconSize + gap
        // Wrap the address instead of letting it run across a wide (landscape) photo.
        val textW = minOf(width - textX - padX, (if (narrow) 0.6f else 0.74f) * u0).toInt().coerceAtLeast(1)
        val addrLayout = StaticLayout.Builder.obtain(addrText, 0, addrText.length, addrPaint, textW)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(0f, 1.0f)
            .setIncludePad(false)
            .setMaxLines(2)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()

        val addrBottom = height - padBottom
        val addrTop = addrBottom - addrLayout.height
        val rowGap = 0.02f * u
        val tfm = timePaint.fontMetrics
        val rowH = maxOf(iconSize, tfm.descent - tfm.ascent)
        val rowCenter = addrTop - rowGap - rowH / 2
        val rowTop = rowCenter - rowH / 2

        // --- light scrim, just behind the text ---
        val scrimTop = (rowTop - 2.2f * padBottom).coerceAtLeast(0f)
        canvas.drawRect(0f, scrimTop, width.toFloat(), height.toFloat(), Paint().apply {
            shader = LinearGradient(
                0f, scrimTop, 0f, height.toFloat(),
                intArrayOf(0x00000000, 0x26000000, 0x4D000000),
                floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
            )
        })

        // --- row 1: clock time | calendar date | ---
        var x = padX
        drawIcon(canvas, CLOCK, x, rowCenter - iconSize / 2, iconSize, iconPaint)
        x += iconSize + gap
        canvas.drawText(timeText, x, baselineFor(rowCenter, timePaint), timePaint)
        x += timePaint.measureText(timeText) + 0.02f * u

        val barW = 0.006f * u
        val barH = iconSize * 1.15f
        x = drawBar(canvas, x, rowCenter, barW, barH, accentPaint) + 0.02f * u

        val calSize = iconSize * 0.92f
        drawIcon(canvas, CALENDAR, x, rowCenter - calSize / 2, calSize, iconPaint)
        x += calSize + gap
        canvas.drawText(dateText, x, baselineFor(rowCenter, datePaint), datePaint)
        x += datePaint.measureText(dateText) + 0.02f * u
        drawBar(canvas, x, rowCenter, barW, barH, accentPaint)

        // --- row 2: pin + address ---
        val pinSize = iconSize * 1.15f
        val firstLineCenter = addrTop + (addrLayout.getLineBottom(0) - addrLayout.getLineTop(0)) / 2f
        drawPin(canvas, padX + (iconSize - pinSize) / 2, firstLineCenter - pinSize / 2, pinSize, accentPaint)
        canvas.save()
        canvas.translate(textX, addrTop)
        addrLayout.draw(canvas)
        canvas.restore()
    }

    /**
     * Tall, narrow block:
     *
     *   08:02 | 30/11/2026
     *         | Thứ hai
     *   (pin) 974 Đ. Quang Trung, Cẩm Thành,
     *         Quảng Ngãi
     */
    private fun drawClassic(canvas: Canvas, width: Int, height: Int, d: StampData) {
        val u = minOf(width, height).toFloat()
        val padX = 0.045f * u
        val padBottom = 0.05f * u
        val shadowR = 0.006f * u
        val shadowC = 0x8C000000.toInt()

        fun paint(size: Float, face: Typeface) = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = size
            textScaleX = SQUEEZE
            typeface = face
            setShadowLayer(shadowR, 0f, shadowR / 3, shadowC)
        }
        val timePaint = paint(0.165f * u, boldFace)
        val secPaint = paint(0.07f * u, boldFace)
        val datePaint = paint(0.054f * u, mediumFace)
        val addrPaint = paint(0.05f * u, mediumFace)
        val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ACCENT
            setShadowLayer(shadowR * 1.2f, 0f, 0f, 0xB3FFFFFF.toInt())
        }

        val timeText = SimpleDateFormat("HH:mm", Locale.US).format(d.timeMillis)
        val secText = if (d.showSeconds) SimpleDateFormat(":ss", Locale.US).format(d.timeMillis) else null
        val dateText = SimpleDateFormat("dd/MM/yyyy", Locale.US).format(d.timeMillis)
        val dayText = weekday(d.timeMillis)
        val addrText = keepPlacesWhole(d.address ?: coordsText(d) ?: d.noLocationText)

        // --- address (bottom) ---
        val pinSize = 0.05f * u
        val pinGap = 0.012f * u
        val textX = padX + pinSize + pinGap
        val textW = minOf(width - textX - padX, 0.62f * u).toInt().coerceAtLeast(1)
        val addrLayout = StaticLayout.Builder.obtain(addrText, 0, addrText.length, addrPaint, textW)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(0f, 1.0f)
            .setIncludePad(false)
            .setMaxLines(2)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()
        val addrTop = height - padBottom - addrLayout.height

        // --- time block ---
        val capH = -timePaint.fontMetrics.ascent * 0.72f
        val timeBaseline = addrTop - 0.03f * u
        val blockTop = timeBaseline - capH

        val scrimTop = (blockTop - 2f * padBottom).coerceAtLeast(0f)
        canvas.drawRect(0f, scrimTop, width.toFloat(), height.toFloat(), Paint().apply {
            shader = LinearGradient(
                0f, scrimTop, 0f, height.toFloat(),
                intArrayOf(0x00000000, 0x26000000, 0x4D000000),
                floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
            )
        })

        var x = padX
        canvas.drawText(timeText, x, timeBaseline, timePaint)
        x += timePaint.measureText(timeText)
        if (secText != null) {
            canvas.drawText(secText, x, timeBaseline, secPaint)
            x += secPaint.measureText(secText)
        }
        x += 0.026f * u
        val barW = 0.008f * u
        drawBar(canvas, x, (blockTop + timeBaseline) / 2, barW, capH, accentPaint)
        x += barW + 0.026f * u

        val dateCap = -datePaint.fontMetrics.ascent * 0.72f
        canvas.drawText(dateText, x, blockTop + dateCap, datePaint)
        canvas.drawText(dayText, x, timeBaseline, datePaint)

        // --- pin + address ---
        val firstLineCenter = addrTop + (addrLayout.getLineBottom(0) - addrLayout.getLineTop(0)) / 2f
        drawPin(canvas, padX, firstLineCenter - pinSize / 2, pinSize, accentPaint)
        canvas.save()
        canvas.translate(textX, addrTop)
        addrLayout.draw(canvas)
        canvas.restore()
    }

    /**
     * Maps an upright canvas of [contentSize] onto a camera buffer whose [crop] region must be
     * rotated clockwise by [rotationDegrees] to be viewed upright (as a video player does).
     */
    fun bufferMatrix(crop: android.graphics.Rect, rotationDegrees: Int, mirroring: Boolean): Pair<Matrix, android.util.Size> {
        val swap = rotationDegrees % 180 != 0
        val cw = if (swap) crop.height() else crop.width()
        val ch = if (swap) crop.width() else crop.height()
        val m = Matrix().apply {
            postTranslate(-cw / 2f, -ch / 2f)
            if (mirroring) postScale(-1f, 1f)
            postRotate(-rotationDegrees.toFloat())
            postTranslate(crop.exactCenterX(), crop.exactCenterY())
        }
        return m to android.util.Size(cw, ch)
    }

    /**
     * Wrap only after commas: spaces inside "Cẩm Thành" become non-breaking so a place name is
     * never split across lines. A part too long for one line still breaks inside.
     */
    fun keepPlacesWhole(text: String): String =
        text.split(", ").joinToString(", ") { it.replace(' ', '\u00A0') }

    /** Baseline that visually centres digits / capitals on [centerY]. */
    private fun baselineFor(centerY: Float, p: Paint): Float {
        val capH = -p.fontMetrics.ascent * 0.72f
        return centerY + capH / 2
    }

    private fun drawBar(c: Canvas, x: Float, cy: Float, w: Float, h: Float, p: Paint): Float {
        c.drawRoundRect(RectF(x, cy - h / 2, x + w, cy + h / 2), w / 2, w / 2, p)
        return x + w
    }

    private fun drawIcon(c: Canvas, src: Path, x: Float, y: Float, size: Float, p: Paint) {
        val m = Matrix().apply { setScale(size / 24f, size / 24f); postTranslate(x, y) }
        val path = Path(src).apply { transform(m) }
        c.drawPath(path, p)
    }

    private fun drawPin(c: Canvas, x: Float, y: Float, size: Float, accent: Paint) {
        val m = Matrix().apply { setScale(size / 24f, size / 24f); postTranslate(x, y) }
        val body = Path(PIN).apply { transform(m) }
        val hole = Path(PIN_HOLE).apply { transform(m) }
        c.drawPath(body, accent)
        c.drawPath(hole, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE })
    }
}
