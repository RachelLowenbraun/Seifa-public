package com.seifa.trip

import android.util.Log
import com.seifa.location.LatLng
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "TripRepository"

/**
 * Phase 2 stopgap: keeps trips in memory (lost on process death) and logs
 * everything instead of writing to a database. See [TripRepository]'s doc
 * for why this exists instead of a Room-backed implementation yet.
 */
@Singleton
class InMemoryTripRepository @Inject constructor() : TripRepository {

    private val lock = Any()
    private val trips = mutableMapOf<Long, Trip>()
    private var nextId = 1L
    private var activeTripId: Long? = null

    override suspend fun startTrip(location: LatLng, timestamp: Long): Long = synchronized(lock) {
        val id = nextId++
        trips[id] = Trip(
            id = id,
            startTime = timestamp,
            endTime = null,
            startLat = location.latitude,
            startLon = location.longitude,
            endLat = null,
            endLon = null,
            status = TripStatus.ACTIVE
        )
        activeTripId = id
        Log.i(TAG, "Trip $id started at $location, t=$timestamp")
        id
    }

    override suspend fun endTrip(tripId: Long, location: LatLng, timestamp: Long) {
        // Explicit block body (not `= synchronized(lock) { ... }`): the
        // block's last statement was Log.i(), which returns Int — that
        // silently made the whole function infer an Int return type
        // instead of the interface's declared Unit.
        val found = synchronized(lock) {
            val trip = trips[tripId] ?: return@synchronized false
            trips[tripId] = trip.copy(
                endTime = timestamp,
                endLat = location.latitude,
                endLon = location.longitude,
                status = TripStatus.COMPLETED
            )
            if (activeTripId == tripId) activeTripId = null
            true
        }

        if (found) {
            Log.i(TAG, "Trip $tripId ended at $location, t=$timestamp")
        } else {
            Log.w(TAG, "endTrip called for unknown trip $tripId")
        }
    }

    override suspend fun recordEvent(tripId: Long?, description: String, timestamp: Long) {
        Log.d(TAG, "Event trip=$tripId t=$timestamp: $description")
    }

    override suspend fun activeTripId(): Long? = synchronized(lock) { activeTripId }
}
