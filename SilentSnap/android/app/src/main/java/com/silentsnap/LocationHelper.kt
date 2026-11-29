package com.silentsnap

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.telephony.CellIdentityGsm
import android.telephony.CellIdentityLte
import android.telephony.CellIdentityNr
import android.telephony.CellIdentityWcdma
import android.telephony.CellInfo
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellInfoWcdma
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.util.Locale

/**
 * Multi-Tier Location Helper for SilentSnap:
 * - Tier 1: High Accuracy GPS & Network Satellite/Cell lock (3-10m)
 * - Tier 2: Instant Last Known Location Cache fallback
 * - Cell Tower Telemetry: Serving carrier, radio type, MCC/MNC/TAC/CellID/dBm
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

    @Volatile
    private var cachedAreaName: String? = null
    @Volatile
    private var cachedAreaLat: Double = 0.0
    @Volatile
    private var cachedAreaLng: Double = 0.0
    @Volatile
    private var isResolvingArea: Boolean = false

    private val mainHandler = Handler(Looper.getMainLooper())

    fun hasFinePermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }

    fun hasPermission(context: Context): Boolean {
        val fine = hasFinePermission(context)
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

                // If accuracy is acceptable (< 25m), or GPS is off and Network gave a fix, unregister early
                if (location.accuracy <= 25f || (!gpsOn && netOn)) {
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

    private fun isValidCellValue(value: Long): Boolean {
        return value > 0L && value != Int.MAX_VALUE.toLong() && value != Long.MAX_VALUE
    }

    @Suppress("DEPRECATION")
    private fun resolveMccMnc(
        mccString: String?,
        mncString: String?,
        legacyMcc: Int,
        legacyMnc: Int,
        fallbackMcc: String,
        fallbackMnc: String
    ): Pair<String, String> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return Pair(
                mccString?.takeIf { it.isNotBlank() } ?: fallbackMcc,
                mncString?.takeIf { it.isNotBlank() } ?: fallbackMnc
            )
        }
        val mccStr = if (legacyMcc in 1 until Int.MAX_VALUE) String.format(Locale.US, "%03d", legacyMcc) else fallbackMcc
        val mncStr = if (legacyMnc in 0 until Int.MAX_VALUE) String.format(Locale.US, "%02d", legacyMnc) else fallbackMnc
        return Pair(mccStr, mncStr)
    }

    private fun buildCellJson(
        radio: String,
        mcc: String,
        mnc: String,
        tac: Int,
        cellId: Long,
        pci: Int,
        dbm: Int,
        registered: Boolean
    ): JSONObject? {
        if (!isValidCellValue(cellId)) return null
        return JSONObject().apply {
            put("radio", radio)
            put("mcc", mcc)
            put("mnc", mnc)
            if (tac in 0 until Int.MAX_VALUE) put("tac", tac)
            put("cellId", cellId)
            if (pci in 0 until Int.MAX_VALUE) put("pci", pci)
            if (dbm in -150..-30) put("dbm", dbm)
            put("registered", registered)
            put("towerAvailable", true)
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private fun extractNrCell(cell: CellInfoNr, fallbackMcc: String, fallbackMnc: String): JSONObject? {
        val ci = cell.cellIdentity as? CellIdentityNr ?: return null
        val dbm = try { cell.cellSignalStrength.dbm } catch (_: Exception) { Int.MAX_VALUE }
        return buildCellJson(
            radio = "5G NR",
            mcc = ci.mccString?.takeIf { it.isNotBlank() } ?: fallbackMcc,
            mnc = ci.mncString?.takeIf { it.isNotBlank() } ?: fallbackMnc,
            tac = ci.tac,
            cellId = ci.nci,
            pci = ci.pci,
            dbm = dbm,
            registered = cell.isRegistered
        )
    }

    @Suppress("DEPRECATION")
    private fun extractCellFields(cell: CellInfo, fallbackMcc: String, fallbackMnc: String): JSONObject? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && cell is CellInfoNr) {
            return extractNrCell(cell, fallbackMcc, fallbackMnc)
        }
        val dbm = try { cell.cellSignalStrength.dbm } catch (_: Exception) { Int.MAX_VALUE }
        return when (cell) {
            is CellInfoLte -> {
                val ci: CellIdentityLte = cell.cellIdentity
                val (mcc, mnc) = resolveMccMnc(
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) ci.mccString else null,
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) ci.mncString else null,
                    ci.mcc, ci.mnc, fallbackMcc, fallbackMnc
                )
                buildCellJson("4G LTE", mcc, mnc, ci.tac, ci.ci.toLong(), ci.pci, dbm, cell.isRegistered)
            }
            is CellInfoWcdma -> {
                val ci: CellIdentityWcdma = cell.cellIdentity
                val (mcc, mnc) = resolveMccMnc(
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) ci.mccString else null,
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) ci.mncString else null,
                    ci.mcc, ci.mnc, fallbackMcc, fallbackMnc
                )
                buildCellJson("3G WCDMA", mcc, mnc, ci.lac, ci.cid.toLong(), ci.psc, dbm, cell.isRegistered)
            }
            is CellInfoGsm -> {
                val ci: CellIdentityGsm = cell.cellIdentity
                val (mcc, mnc) = resolveMccMnc(
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) ci.mccString else null,
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) ci.mncString else null,
                    ci.mcc, ci.mnc, fallbackMcc, fallbackMnc
                )
                buildCellJson("2G GSM", mcc, mnc, ci.lac, ci.cid.toLong(), Int.MAX_VALUE, dbm, cell.isRegistered)
            }
            else -> null
        }
    }

    /**
     * Collects serving cellular tower identity & signal metrics (no Accessibility required).
     * Note: On Android 10+, allCellInfo requires ACCESS_FINE_LOCATION and Location toggle ON.
     */
    @SuppressLint("MissingPermission")
    fun getConnectedCellTowerInfo(context: Context): JSONObject {
        val result = JSONObject()
        try {
            val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
            if (tm == null) {
                result.put("towerAvailable", false)
                return result
            }

            val carrier = tm.networkOperatorName?.takeIf { it.isNotBlank() }
                ?: tm.simOperatorName?.takeIf { it.isNotBlank() }
                ?: ""
            val opCode = tm.networkOperator?.takeIf { it.length >= 5 }
                ?: tm.simOperator?.takeIf { it.length >= 5 }
                ?: ""
            val fallbackMcc = if (opCode.length >= 3) opCode.substring(0, 3) else ""
            val fallbackMnc = if (opCode.length >= 5) opCode.substring(3) else ""

            result.put("carrier", carrier)
            if (fallbackMcc.isNotEmpty()) result.put("mcc", fallbackMcc)
            if (fallbackMnc.isNotEmpty()) result.put("mnc", fallbackMnc)

            if (hasFinePermission(context)) {
                val allCells = try { tm.allCellInfo } catch (_: SecurityException) { null } catch (_: Exception) { null }
                if (!allCells.isNullOrEmpty()) {
                    var bestCell: JSONObject? = null
                    for (cell in allCells) {
                        if (cell.isRegistered) {
                            bestCell = extractCellFields(cell, fallbackMcc, fallbackMnc)
                            if (bestCell != null) break
                        }
                    }
                    if (bestCell == null) {
                        for (cell in allCells) {
                            bestCell = extractCellFields(cell, fallbackMcc, fallbackMnc)
                            if (bestCell != null) break
                        }
                    }
                    if (bestCell != null) {
                        if (carrier.isNotEmpty()) bestCell.put("carrier", carrier)
                        return bestCell
                    }
                }
            }

            result.put("towerAvailable", false)
        } catch (e: Exception) {
            Log.d(TAG, "Cell tower read failed: ${e.message}")
            result.put("towerAvailable", false)
        }
        return result
    }

    @Suppress("DEPRECATION")
    private fun resolveAreaNameAsync(context: Context, lat: Double, lng: Double) {
        if (lat == 0.0 && lng == 0.0) return
        val distChanged = kotlin.math.abs(lat - cachedAreaLat) > 0.002 || kotlin.math.abs(lng - cachedAreaLng) > 0.002
        if (!distChanged && !cachedAreaName.isNullOrBlank()) return
        if (isResolvingArea) return

        isResolvingArea = true
        Thread {
            try {
                if (!Geocoder.isPresent()) return@Thread
                val geocoder = Geocoder(context.applicationContext, Locale.getDefault())
                val list = geocoder.getFromLocation(lat, lng, 1)
                if (!list.isNullOrEmpty()) {
                    val addr = list[0]
                    val parts = listOfNotNull(
                        addr.subLocality?.takeIf { it.isNotBlank() },
                        addr.locality?.takeIf { it.isNotBlank() },
                        addr.adminArea?.takeIf { it.isNotBlank() }
                    ).distinct()
                    val area = if (parts.isNotEmpty()) {
                        parts.joinToString(", ")
                    } else {
                        addr.thoroughfare?.takeIf { it.isNotBlank() } ?: addr.featureName ?: ""
                    }
                    if (area.isNotBlank()) {
                        cachedAreaName = area
                        cachedAreaLat = lat
                        cachedAreaLng = lng
                    }
                }
            } catch (_: Exception) {
            } finally {
                isResolvingArea = false
            }
        }.start()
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
        payload.put("cellTower", getConnectedCellTowerInfo(context))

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
            resolveAreaNameAsync(context, loc.latitude, loc.longitude)
            val area = cachedAreaName
            if (!area.isNullOrBlank()) {
                payload.put("areaName", area)
            }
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
            payload.put("tier", 3) // Will trigger Server Cell Tower / IP Geolocation fallback
        }

        return payload
    }
}
