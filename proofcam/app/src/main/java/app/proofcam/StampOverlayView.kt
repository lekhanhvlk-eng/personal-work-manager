package app.proofcam

import android.content.Context
import android.graphics.Canvas
import android.util.AttributeSet
import android.view.View

/**
 * Shows, over the viewfinder, exactly the stamp that will be printed on the photo.
 * When the phone is held sideways the stamp is drawn along the physical bottom edge,
 * matching the landscape photo that will be saved.
 */
class StampOverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    var data: StampData? = null
        set(value) {
            field = value
            invalidate()
        }

    /** Physical device rotation, clockwise: 0, 90 (left side up), 180, 270 (right side up). */
    var deviceRotation: Int = 0
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    override fun onDraw(canvas: Canvas) {
        val d = data ?: return
        val w = width
        val h = height
        canvas.save()
        when (deviceRotation) {
            90 -> { canvas.translate(0f, h.toFloat()); canvas.rotate(-90f) }
            180 -> { canvas.translate(w.toFloat(), h.toFloat()); canvas.rotate(180f) }
            270 -> { canvas.translate(w.toFloat(), 0f); canvas.rotate(90f) }
        }
        if (deviceRotation == 90 || deviceRotation == 270) StampRenderer.draw(canvas, h, w, d)
        else StampRenderer.draw(canvas, w, h, d)
        canvas.restore()
    }
}
