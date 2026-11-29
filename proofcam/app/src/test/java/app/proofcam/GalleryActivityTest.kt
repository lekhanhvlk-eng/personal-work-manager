package app.proofcam

import android.view.View
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import android.os.Looper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GalleryActivityTest {
    @Test fun opensWithNoPhotos() {
        val a = Robolectric.buildActivity(GalleryActivity::class.java).setup().get()
        // Let the background listing post back to the main thread.
        Thread.sleep(300)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.VISIBLE, a.findViewById<View>(R.id.empty).visibility)
    }
}
