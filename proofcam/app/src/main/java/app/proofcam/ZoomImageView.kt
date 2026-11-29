package app.proofcam

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.appcompat.widget.AppCompatImageView

/** ImageView with pinch-zoom, pan and double-tap zoom; plays nicely inside a ViewPager2. */
class ZoomImageView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : AppCompatImageView(context, attrs) {

    var onSingleTap: (() -> Unit)? = null

    private val base = Matrix()
    private val user = Matrix()
    private val draw = Matrix()
    private var scale = 1f
    private val maxScale = 6f

    init { scaleType = ScaleType.MATRIX }

    val isZoomed get() = scale > 1.01f

    override fun setImageBitmap(bm: Bitmap?) {
        super.setImageBitmap(bm)
        reset()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        reset()
    }

    fun reset() {
        val d = drawable ?: return
        if (width == 0 || height == 0) return
        base.setRectToRect(
            RectF(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat()),
            RectF(0f, 0f, width.toFloat(), height.toFloat()),
            Matrix.ScaleToFit.CENTER
        )
        user.reset()
        scale = 1f
        apply()
    }

    private fun apply() {
        clamp()
        draw.set(base)
        draw.postConcat(user)
        imageMatrix = draw
    }

    /** Keeps the image covering the view (no empty gaps) while zoomed. */
    private fun clamp() {
        val d = drawable ?: return
        val m = Matrix(base).apply { postConcat(user) }
        val r = RectF(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat())
        m.mapRect(r)
        var dx = 0f
        var dy = 0f
        if (r.width() <= width) dx = (width - r.width()) / 2 - r.left
        else if (r.left > 0) dx = -r.left else if (r.right < width) dx = width - r.right
        if (r.height() <= height) dy = (height - r.height()) / 2 - r.top
        else if (r.top > 0) dy = -r.top else if (r.bottom < height) dy = height - r.bottom
        user.postTranslate(dx, dy)
    }

    private fun zoomBy(f: Float, fx: Float, fy: Float) {
        val target = (scale * f).coerceIn(1f, maxScale)
        val real = target / scale
        scale = target
        user.postScale(real, real, fx, fy)
        apply()
    }

    private val scaleDetector = ScaleGestureDetector(context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                zoomBy(d.scaleFactor, d.focusX, d.focusY); return true
            }
        })

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean { onSingleTap?.invoke(); return true }
        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (isZoomed) reset() else zoomBy(2.5f, e.x, e.y)
            return true
        }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (!isZoomed) return false
            user.postTranslate(-dx, -dy); apply(); return true
        }
    })

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gestures.onTouchEvent(event)
        // While zoomed (or pinching), keep the pager from stealing the gesture.
        parent?.requestDisallowInterceptTouchEvent(isZoomed || event.pointerCount > 1)
        return true
    }
}
