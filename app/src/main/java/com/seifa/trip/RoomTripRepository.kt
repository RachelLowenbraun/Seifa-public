package com.seifa.trip

import com.seifa.location.LatLng
import com.seifa.safety.data.JourneyEventEntity
import com.seifa.safety.data.SafetyDao
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Room-backed implementation of TripRepository
 * Provides persistent trip storage while maintaining interface compatibility with Phase 2
 *
 * Replaces InMemoryTripRepository for Phase 3 and beyond
 * All operations are suspend functions (coroutine-safe)
 */
// Was @ActivityScoped, which can't be referenced from the app-wide
// @Singleton component — and shouldn't be anyway: DriveMonitoringWorker
// (a WorkManager worker, not tied to any Activity) depends on this
// repository directly. It wraps a @Singleton database (see
// TripRepositoryModule), so @Singleton is the correct scope here too.
@Singleton
class RoomTripRepository @Inject constructor(
    private val tripDao: TripDao,
    private val safetyDao: SafetyDao
) : TripRepository {

    /**
     * Start a new trip at the given location
     * @return Trip ID for reference in subsequent calls
     */
    override suspend fun startTrip(location: LatLng, timestamp: Long): Long {
        val trip = Trip(
            startTime = timestamp,
            startLat = location.latitude,
            startLon = location.longitude,
            status = TripStatus.ACTIVE
        )
        return tripDao.insertTrip(trip)
    }

    /**
     * End an active trip at the given location
     * Updates status to COMPLETED and records end location/time
     */
    override suspend fun endTrip(tripId: Long, location: LatLng, timestamp: Long) {
        tripDao.endTrip(
            tripId = tripId,
            lat = location.latitude,
            lon = location.longitude,
            endTime = timestamp,
            timestamp = timestamp
        )
    }

    /**
     * Record a debug/audit event (optional tripId for events not associated
     * with a trip). Written to the pilot event log alongside the safety
     * events, so one table holds the whole story of a journey.
     */
    override suspend fun recordEvent(tripId: Long?, description: String, timestamp: Long) {
        safetyDao.insertEvent(
            JourneyEventEntity(atMs = timestamp, type = "NOTE", detail = description, tripId = tripId, sessionId = null)
        )
    }

    /**
     * Retrieve the currently active trip ID (if any)
     * Called on app startup to recover state if WorkManager/service was killed
     */
    override suspend fun activeTripId(): Long? {
        val activeTrip = tripDao.getActiveTrip()
        return activeTrip?.id
    }
}
