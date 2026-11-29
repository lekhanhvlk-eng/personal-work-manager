package app.proofcam

import android.annotation.SuppressLint
import android.content.Context
import android.location.Geocoder
import android.location.Location
import android.os.Looper
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Keeps a fresh GPS fix and its street address while the camera is open.
 * Reverse-geocoding needs internet; offline, only coordinates are available.
 */
class LocationTracker(context: Context, private val onChange: () -> Unit) {

    private val appContext = context.applicationContext
    private val client = LocationServices.getFusedLocationProviderClient(appContext)
    private val geocoder = Geocoder(appContext, Locale("vi", "VN"))
    private val geoExecutor = Executors.newSingleThreadExecutor()

    @Volatile var location: Location? = null; private set
    @Volatile var address: String? = null; private set
    private var geocodedAt: Location? = null
    @Volatile private var geocoding = false
    private var lastAttemptAt = 0L

    private val callback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            result.lastLocation?.let { update(it) }
        }
    }

    @SuppressLint("MissingPermission")
    fun start() {
        client.lastLocation.addOnSuccessListener { loc ->
            if (loc != null && location == null &&
                System.currentTimeMillis() - loc.time < 5 * 60_000
            ) update(loc)
        }
        val req = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 2_000)
            .setMinUpdateIntervalMillis(1_000)
            .setWaitForAccurateLocation(false)
            .build()
        client.requestLocationUpdates(req, callback, Looper.getMainLooper())
    }

    fun stop() {
        client.removeLocationUpdates(callback)
    }

    /** True if the fix is recent enough to stand behind as "where the photo was taken". */
    fun isFresh(now: Long = System.currentTimeMillis()): Boolean =
        location?.let { now - it.time < 2 * 60_000 } ?: false

    private fun update(loc: Location) {
        location = loc
        val last = geocodedAt
        // Re-geocode when we have no address yet or moved more than ~25 m.
        val moved = last?.distanceTo(loc) ?: Float.MAX_VALUE
        // An address from far away must not be printed on a photo taken here.
        if (moved > 150f) address = null
        val now = System.currentTimeMillis()
        if (!geocoding && moved > 25f && now - lastAttemptAt > 10_000) {
            lastAttemptAt = now
            reverseGeocode(loc)
        }
        onChange()
    }

    @Suppress("DEPRECATION")
    private fun reverseGeocode(loc: Location) {
        if (!Geocoder.isPresent()) return
        geocoding = true
        geoExecutor.execute {
            try {
                val list = geocoder.getFromLocation(loc.latitude, loc.longitude, 1)
                val text = list?.firstOrNull()?.let { AddressFormatter.format(it) }
                if (!text.isNullOrBlank()) {
                    address = text
                    geocodedAt = loc
                }
            } catch (_: Exception) {
                // Offline or service unavailable: keep coordinates only, retry on next fix.
            } finally {
                geocoding = false
                onChange()
            }
        }
    }

    fun shutdown() {
        stop()
        geoExecutor.shutdown()
    }
}
