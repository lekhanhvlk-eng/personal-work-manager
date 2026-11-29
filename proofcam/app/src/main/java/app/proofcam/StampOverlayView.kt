package app.proofcam

import android.content.Context
import android.graphics.Canvas
import android.util.AttributeSet
import android.view.View

/** Shows, over the viewfinder, exactly the stamp that will be printed on the photo. */
class StampOverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    var data: StampData? = null
        set(value) {
            field = value
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        data?.let { StampRenderer.draw(canvas, width, height, it) }
    }
}
