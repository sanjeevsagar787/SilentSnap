package com.silentsnap

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import org.json.JSONObject

/**
 * Multi-Tier Location Helper for SilentSnap:
 * - Tier 1: High Accuracy GPS & Network Satellite/Cell lock (3-10m)
 * - Tier 2: Instant Last Known Location Cache fallback
 * - Safety: GPS hardware stays active only for ~8s on-demand to preserve 100% battery
 */
object LocationHelper {
    private const val TAG = "SilentSnapLocation"

    @Volatile
    private var cachedLocation: Location? = null
    @Volatile
    private var cachedLocationTime: Long = 0L
    @Volatile
    private var isLocating: Boolean = false

    private val mainHandler = Handler(Looper.getMainLooper())

    fun hasPermission(context: Context): Boolean {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    fun isGpsEnabled(context: Context): Boolean {
        return try {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            lm?.isProviderEnabled(LocationManager.GPS_PROVIDER) ?: false
        } catch (_: Exception) {
            false
        }
    }

    fun isNetworkEnabled(context: Context): Boolean {
        return try {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            lm?.isProviderEnabled(LocationManager.NETWORK_PROVIDER) ?: false
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Tier 2: Read best last known cached location instantly (0ms delay, 0 battery).
     */
    fun getLastKnownLocation(context: Context): Location? {
        if (!hasPermission(context)) return cachedLocation

        return try {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return cachedLocation
            val providers = listOf(
                LocationManager.GPS_PROVIDER,
                LocationManager.NETWORK_PROVIDER,
                LocationManager.PASSIVE_PROVIDER
            )

            var bestLoc: Location? = cachedLocation
            for (p in providers) {
                try {
                    val loc = lm.getLastKnownLocation(p) ?: continue
                    if (bestLoc == null || loc.time > bestLoc.time) {
                        bestLoc = loc
                    }
                } catch (_: SecurityException) {}
            }

            if (bestLoc != null) {
                cachedLocation = bestLoc
                cachedLocationTime = bestLoc.time
            }
            bestLoc
        } catch (e: Exception) {
            Log.w(TAG, "Error fetching last known location: ${e.message}")
            cachedLocation
        }
    }

    /**
     * Tier 1: Request fresh high-accuracy satellite/network fix with safety timeout (8s max).
     */
    fun requestFreshLocation(
        context: Context,
        timeoutMs: Long = 8000L,
        onComplete: ((Location?) -> Unit)? = null
    ) {
        if (!hasPermission(context)) {
            Log.w(TAG, "Cannot request fresh location: Permission not granted")
            onComplete?.invoke(getLastKnownLocation(context))
            return
        }

        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        if (lm == null) {
            onComplete?.invoke(null)
            return
        }

        val gpsOn = isGpsEnabled(context)
        val netOn = isNetworkEnabled(context)

        if (!gpsOn && !netOn) {
            Log.w(TAG, "Neither GPS nor Network location provider is enabled on phone")
            onComplete?.invoke(getLastKnownLocation(context))
            return
        }

        if (isLocating) {
            Log.d(TAG, "Location request already in progress, waiting for existing listener...")
            return
        }

        isLocating = true
        Log.i(TAG, "Requesting fresh location fix (timeout ${timeoutMs}ms)...")

        var listenerRef: LocationListener? = null
        var timeoutRunnableRef: Runnable? = null

        fun cleanup() {
            try {
                listenerRef?.let { lm.removeUpdates(it) }
            } catch (_: Exception) {}
            timeoutRunnableRef?.let { mainHandler.removeCallbacks(it) }
            isLocating = false
        }

        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                Log.i(TAG, "Received location update: ${location.latitude}, ${location.longitude} (acc: ${location.accuracy}m, prov: ${location.provider})")
                cachedLocation = location
                cachedLocationTime = System.currentTimeMillis()

                // If accuracy is acceptable (< 25m), unregister early to save battery
                if (location.accuracy <= 25f) {
                    cleanup()
                    onComplete?.invoke(location)
                }
            }

            override fun onProviderDisabled(provider: String) {}
            override fun onProviderEnabled(provider: String) {}
            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        }
        listenerRef = listener

        val timeoutRunnable = Runnable {
            Log.d(TAG, "Location request timeout reached (${timeoutMs}ms). Powering down GPS listener.")
            cleanup()
            onComplete?.invoke(cachedLocation ?: getLastKnownLocation(context))
        }
        timeoutRunnableRef = timeoutRunnable

        mainHandler.post {
            try {
                if (gpsOn) {
                    lm.requestLocationUpdates(
                        LocationManager.GPS_PROVIDER,
                        1000L,
                        0f,
                        listener,
                        Looper.getMainLooper()
                    )
                }
                if (netOn) {
                    lm.requestLocationUpdates(
                        LocationManager.NETWORK_PROVIDER,
                        1000L,
                        0f,
                        listener,
                        Looper.getMainLooper()
                    )
                }
                mainHandler.postDelayed(timeoutRunnable, timeoutMs)
            } catch (e: SecurityException) {
                Log.e(TAG, "SecurityException while requesting location updates", e)
                cleanup()
                onComplete?.invoke(null)
            } catch (e: Exception) {
                Log.e(TAG, "Exception while requesting location updates", e)
                cleanup()
                onComplete?.invoke(null)
            }
        }
    }

    /**
     * Builds standard JSON object for server poll attachment.
     */
    fun getLocationPayload(context: Context): JSONObject {
        val payload = JSONObject()
        val gpsOn = isGpsEnabled(context)
        val netOn = isNetworkEnabled(context)
        val hasPerm = hasPermission(context)

        payload.put("gpsEnabled", gpsOn)
        payload.put("networkEnabled", netOn)
        payload.put("hasPermission", hasPerm)

        val loc = cachedLocation ?: getLastKnownLocation(context)
        if (loc != null) {
            val isFresh = (System.currentTimeMillis() - loc.time) < 120000 // fresh if < 2 mins old
            payload.put("latitude", loc.latitude)
            payload.put("longitude", loc.longitude)
            payload.put("accuracy", loc.accuracy.toDouble())
            payload.put("altitude", loc.altitude)
            payload.put("speed", loc.speed.toDouble())
            payload.put("bearing", loc.bearing.toDouble())
            payload.put("provider", loc.provider ?: "unknown")
            payload.put("timestamp", loc.time)
            payload.put("isLastKnown", !isFresh)
            payload.put("tier", if (isFresh) 1 else 2)
        } else {
            payload.put("latitude", 0.0)
            payload.put("longitude", 0.0)
            payload.put("accuracy", 0.0)
            payload.put("altitude", 0.0)
            payload.put("speed", 0.0)
            payload.put("bearing", 0.0)
            payload.put("provider", "none")
            payload.put("timestamp", 0L)
            payload.put("isLastKnown", false)
            payload.put("tier", 3) // Will trigger Server IP Geolocation Tier 3
        }

        return payload
    }
}
