package app.proofcam

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.Calendar
import java.util.TimeZone

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StampRendererTest {

    private val time = Calendar.getInstance(TimeZone.getTimeZone("Asia/Ho_Chi_Minh")).apply {
        set(2026, Calendar.NOVEMBER, 29, 14, 6, 0)
    }.timeInMillis

    @Test fun weekdayIsVietnamese() {
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Ho_Chi_Minh"))
        assertEquals("Chủ nhật", StampRenderer.weekday(time))
    }

    @Test fun cleansGeocoderLine() {
        assertEquals(
            "12 Đường số 4, Cẩm Thành, Quảng Ngãi",
            AddressFormatter.clean("12 Đường số 4, Cẩm Thành, Quảng Ngãi 570000, Việt Nam")
        )
        assertEquals(
            "Cẩm Thành, Quảng Ngãi",
            AddressFormatter.clean("4R6V+2C Cẩm Thành, Quảng Ngãi, Vietnam")
        )
    }

    @Test fun abbreviatesAdminWords() {
        assertEquals(
            "Khu dân cư Bắc sông Trà Khúc, P. Cẩm Thành, TP. Quảng Ngãi, Quảng Ngãi",
            AddressFormatter.clean("Khu dân cư Bắc sông Trà Khúc, Phường Cẩm Thành, Thành phố Quảng Ngãi, Tỉnh Quảng Ngãi, Việt Nam")
        )
    }

    private fun render(w: Int, h: Int, d: StampData, name: String) {
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Ho_Chi_Minh"))
        StampRenderer.init(org.robolectric.RuntimeEnvironment.getApplication())
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), Paint().apply {
            shader = LinearGradient(0f, 0f, w.toFloat(), h.toFloat(),
                intArrayOf(0xFF9FB4C7.toInt(), 0xFFD9D2C5.toInt(), 0xFF8A8F86.toInt()),
                null, Shader.TileMode.CLAMP)
        })
        StampRenderer.draw(c, w, h, d)
        val out = File("build/stamp-preview").apply { mkdirs() }
        File(out, name).outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun overlayFollowsLandscape() {
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Ho_Chi_Minh"))
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        for (rot in listOf(90, 270)) {
            val v = StampOverlayView(ctx)
            v.data = StampData(time, "Đ. số 4, Cẩm Thành, Quảng Ngãi", 15.12063, 108.80412, 6f)
            v.deviceRotation = rot
            v.layout(0, 0, 1080, 1440)
            val bmp = Bitmap.createBitmap(1080, 1440, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            c.drawColor(0xFF8899AA.toInt())
            v.draw(c)
            val out = File("build/stamp-preview").apply { mkdirs() }
            File(out, "overlay-rot$rot.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    /** Simulates a camera buffer + rotation metadata, as a video player would show it. */
    @Test fun videoFrameStampIsUpright() {
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Ho_Chi_Minh"))
        StampRenderer.init(org.robolectric.RuntimeEnvironment.getApplication())
        val d = StampData(time, "Đ. số 4, Cẩm Thành, Quảng Ngãi", 15.12063, 108.80412, 6f, showSeconds = true)
        for (rot in listOf(90, 0, 270)) {
            val buf = Bitmap.createBitmap(1440, 1080, Bitmap.Config.ARGB_8888)
            val c = Canvas(buf)
            c.drawColor(0xFF667788.toInt())
            val (m, size) = StampRenderer.bufferMatrix(android.graphics.Rect(0, 0, 1440, 1080), rot, false)
            c.save(); c.concat(m)
            StampRenderer.draw(c, size.width, size.height, d)
            c.restore()
            val shown = Bitmap.createBitmap(buf, 0, 0, buf.width, buf.height,
                android.graphics.Matrix().apply { postRotate(rot.toFloat()) }, true)
            File("build/stamp-preview", "video-rot$rot.png").outputStream().use {
                shown.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        }
    }

    @Test fun styleOptions() {
        val d = StampData(time, "974 Đ. Quang Trung, Cẩm Thành, Quảng Ngãi", 15.12063, 108.80412, 6f)
        for (st in StampRenderer.Style.values()) {
            StampRenderer.style = st
            render(1080, 1440, d, "style-${st.name.lowercase()}.png")
            render(1440, 1080, d, "style-${st.name.lowercase()}-land.png")
            render(1080, 1440, d.copy(showSeconds = true), "style-${st.name.lowercase()}-video.png")
        }
        StampRenderer.style = StampRenderer.Style.CLASSIC
    }

    @Test fun renderSamples() {
        val full = StampData(time, "12 Đường số 4, Cẩm Thành, Quảng Ngãi", 15.12063, 108.80412, 6f)
        render(1080, 1440, full.copy(address = "Đ. số 4, Cẩm Thành, Quảng Ngãi"), "portrait.png")
        render(1440, 1080, full.copy(address = "Đ. số 4, Cẩm Thành, Quảng Ngãi"), "landscape.png")
        render(1440, 1080, full.copy(address = "345 Phạm Văn Đồng, Bình Sơn, Quảng Ngãi"), "landscape-long.png")
        render(1080, 1440, full.copy(address = AddressFormatter.clean("Khu dân cư Bắc sông Trà Khúc, Phường Cẩm Thành, Thành phố Quảng Ngãi, Tỉnh Quảng Ngãi, Việt Nam")), "long-address.png")
        render(1080, 1440, full.copy(address = null), "offline.png")
        render(1080, 1440, StampData(time, null, null, null, null), "no-location.png")
    }
}
