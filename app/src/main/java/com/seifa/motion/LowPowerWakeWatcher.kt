package com.seifa.motion

import android.annotation.SuppressLint
import android.location.Location
import android.os.Looper
import android.util.Log
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.Priority
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "LowPowerWakeWatcher"

/** A location fix reporting at least this speed (m/s, ~20 km/h) means "probably driving". */
internal val WAKE_SPEED_MPS: Float get() = com.seifa.rules.SeifaRules.DEFAULT.batterySaving.wakeSpeedKmh / 3.6f

/** How often to ask for a cheap Wi-Fi/cell location while idle. */
internal val IDLE_LOCATION_INTERVAL_MS: Long get() = com.seifa.rules.SeifaRules.DEFAULT.batterySaving.idleLocationSeconds * 1000L

/** Moving at least this far between two cheap fixes, fast, also means "probably driving". */
internal val WAKE_DISTANCE_M: Float get() = com.seifa.rules.SeifaRules.DEFAULT.batterySaving.wakeDistanceM

/**
 * While no drive is going on, watches for hints that one has started
 * without using GPS:
 *  - "passive" fixes: locations the phone is getting anyway for other
 *    apps (Waze, Maps). Free. A fast one wakes Seifa straight away.
 *  - a cheap Wi-Fi/cell fix every few minutes: a big jump between two of
 *    them means the phone is in a vehicle.
 * (Android's "in a vehicle" activity detection is the third hint; it is
 * watched in [DriveDetectionEngine].)
 */
@Singleton
class LowPowerWakeWatcher @Inject constructor(
    private val fusedLocationClient: FusedLocationProviderClient,
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: android.content.Context
) {
    /** Charging started or a Bluetooth device (often the car) connected: likely getting into the car. */
    private val plugReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: android.content.Context, intent: android.content.Intent) {
            when (intent.action) {
                android.content.Intent.ACTION_POWER_CONNECTED -> wake("charging started")
                android.bluetooth.BluetoothDevice.ACTION_ACL_CONNECTED -> wake("Bluetooth connected")
            }
        }
    }

    private val _wakes = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val wakes: Flow<String> = _wakes

    private var watching = false
    private var lastCheap: Location? = null

    private val passiveCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            result.locations.forEach { loc ->
                if (loc.hasSpeed() && loc.speed >= WAKE_SPEED_MPS) wake("passive fix at ${loc.speed} m/s")
            }
        }
    }

    private val cheapCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            val loc = result.lastLocation ?: return
            if (loc.hasSpeed() && loc.speed >= WAKE_SPEED_MPS) {
                wake("cheap fix at ${loc.speed} m/s")
            }
            val previous = lastCheap
            lastCheap = loc
            if (previous != null) {
                val meters = previous.distanceTo(loc)
                val seconds = (loc.time - previous.time) / 1000f
                // Wi-Fi/cell fixes can be hundreds of meters off: only a jump
                // well beyond both fixes' error counts.
                val noise = 2f * (previous.accuracy + loc.accuracy)
                if (seconds > 0 && meters > maxOf(WAKE_DISTANCE_M, noise) && meters / seconds >= WAKE_SPEED_MPS) {
                    wake("moved ${meters.toInt()} m in ${seconds.toInt()} s")
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun start() {
        if (watching) return
        watching = true
        lastCheap = null
        runCatching {
            val filter = android.content.IntentFilter().apply {
                addAction(android.content.Intent.ACTION_POWER_CONNECTED)
                addAction(android.bluetooth.BluetoothDevice.ACTION_ACL_CONNECTED)
            }
            androidx.core.content.ContextCompat.registerReceiver(
                context, plugReceiver, filter, androidx.core.content.ContextCompat.RECEIVER_EXPORTED
            )
        }.onFailure { Log.w(TAG, "Couldn't listen for charging/Bluetooth", it) }
        runCatching {
            fusedLocationClient.requestLocationUpdates(
                LocationRequest.Builder(Priority.PRIORITY_PASSIVE, 10_000L).build(),
                passiveCallback, Looper.getMainLooper()
            )
            fusedLocationClient.requestLocationUpdates(
                LocationRequest.Builder(Priority.PRIORITY_BALANCED_POWER_ACCURACY, IDLE_LOCATION_INTERVAL_MS)
                    .setMinUpdateIntervalMillis(30_000L)
                    .build(),
                cheapCallback, Looper.getMainLooper()
            )
        }.onFailure { Log.w(TAG, "Couldn't start low-power location", it) }
    }

    fun stop() {
        if (!watching) return
        watching = false
        runCatching { context.unregisterReceiver(plugReceiver) }
        runCatching {
            fusedLocationClient.removeLocationUpdates(passiveCallback)
            fusedLocationClient.removeLocationUpdates(cheapCallback)
        }
    }

    private fun wake(reason: String) {
        Log.i(TAG, "Wake: $reason")
        _wakes.tryEmit(reason)
    }
}
