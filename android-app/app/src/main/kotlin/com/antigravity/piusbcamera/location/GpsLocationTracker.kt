package com.antigravity.piusbcamera.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import java.util.Locale
import kotlin.math.abs

data class GpsCoordinate(
    val latitude: Double,
    val longitude: Double,
    val altitudeM: Double? = null,
    val accuracyM: Float? = null,
    val speedMps: Float? = null,
    val provider: String = "gps",
    val timestampMs: Long = System.currentTimeMillis()
) {
    fun formatLatLonHemisphere(): String {
        val latHemi = if (latitude >= 0.0) "N" else "S"
        val lonHemi = if (longitude >= 0.0) "E" else "W"
        return String.format(Locale.US, "%.6f°%s, %.6f°%s", abs(latitude), latHemi, abs(longitude), lonHemi)
    }

    fun formatDecimalPair(): String {
        return String.format(Locale.US, "%.6f, %.6f", latitude, longitude)
    }

    fun formatHudLine(): String {
        val acc = accuracyM?.let { String.format(Locale.US, " (±%.0fm)", it) } ?: ""
        val alt = altitudeM?.let { String.format(Locale.US, " • Alt %.0fm", it) } ?: ""
        return "GPS ${formatLatLonHemisphere()}$alt$acc"
    }

    fun formatSurveySummary(depthFt: Double, depthM: Double): String {
        val alt = altitudeM?.let { String.format(Locale.US, " | Alt: %.1f m", it) } ?: ""
        val acc = accuracyM?.let { String.format(Locale.US, " (±%.1f m)", it) } ?: ""
        return String.format(
            Locale.US,
            "Borewell GPS: %.6f, %.6f%s%s | Depth: %.1f ft (%.2f m)",
            latitude,
            longitude,
            acc,
            alt,
            depthFt,
            depthM
        )
    }
}

class GpsLocationTracker(private val context: Context) {
    private val locationManager =
        context.getSystemService(Context.LOCATION_SERVICE) as LocationManager

    fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    fun isLocationServicesEnabled(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            locationManager.isLocationEnabled
        } else {
            runCatching {
                locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                    locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
            }.getOrDefault(false)
        }
    }

    /**
     * Streams live GNSS/GPS coordinates directly from the Android device's satellite receiver.
     * Works 100% offline in remote field sites even when Wi-Fi is connected to the Pi 3B+ Hotspot.
     */
    @SuppressLint("MissingPermission")
    fun locationUpdates(intervalMs: Long = 1000L): Flow<GpsCoordinate> = callbackFlow {
        if (!hasLocationPermission()) {
            close()
            return@callbackFlow
        }

        val providers = buildList {
            add(LocationManager.GPS_PROVIDER)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(LocationManager.FUSED_PROVIDER)
            }
            add(LocationManager.NETWORK_PROVIDER)
        }.distinct()

        // Emit best recent cached fix immediately while hardware GNSS locks onto satellites
        var bestInitial: Location? = null
        for (p in providers) {
            val candidate = runCatching { locationManager.getLastKnownLocation(p) }.getOrNull() ?: continue
            if (bestInitial == null || candidate.time > bestInitial.time) {
                bestInitial = candidate
            }
        }
        bestInitial?.let { trySend(it.toGpsCoordinate()) }

        val listener = LocationListener { loc ->
            trySend(loc.toGpsCoordinate())
        }

        for (provider in providers) {
            runCatching {
                if (locationManager.allProviders.contains(provider)) {
                    locationManager.requestLocationUpdates(
                        provider,
                        intervalMs,
                        0f,
                        listener,
                        Looper.getMainLooper()
                    )
                }
            }
        }

        awaitClose {
            runCatching { locationManager.removeUpdates(listener) }
        }
    }

    private fun Location.toGpsCoordinate(): GpsCoordinate {
        return GpsCoordinate(
            latitude = latitude,
            longitude = longitude,
            altitudeM = if (hasAltitude()) altitude else null,
            accuracyM = if (hasAccuracy()) accuracy else null,
            speedMps = if (hasSpeed()) speed else null,
            provider = provider ?: "gps",
            timestampMs = time.takeIf { it > 0L } ?: System.currentTimeMillis()
        )
    }
}
