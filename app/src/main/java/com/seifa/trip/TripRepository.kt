package com.seifa.trip

import com.seifa.location.LatLng

/**
 * The Phase 2 worker's persistence boundary for trips. Deliberately an
 * interface with an in-memory implementation ([InMemoryTripRepository])
 * for now, rather than a Room-backed one: real persistence (entities,
 * DAOs, migrations) is genuinely Phase 3 scope, but
 * [com.seifa.service.background.DriveMonitoringWorker] can't be built or
 * tested at all without something implementing this contract. Swapping in
 * a Room-backed implementation later only requires a new @Binds target in
 * [TripRepositoryModule] — the worker and its tests depend on this
 * interface, not on how trips are actually stored.
 */
interface TripRepository {

    /** Starts a new trip at [location], returning its id. */
    suspend fun startTrip(location: LatLng, timestamp: Long): Long

    /** Ends the trip identified by [tripId] at [location]. */
    suspend fun endTrip(tripId: Long, location: LatLng, timestamp: Long)

    /**
     * Records a debug/audit event, optionally associated with [tripId]
     * (null for events with no active trip, e.g. a drive-start signal that
     * arrived with no location to actually start a trip from).
     */
    suspend fun recordEvent(tripId: Long?, description: String, timestamp: Long)

    /**
     * The currently active trip's id, if any. Consulted when the worker
     * (re)starts, so a worker that got killed and restarted mid-trip
     * recovers its state from the repository instead of assuming no trip
     * is in progress and starting a duplicate one.
     */
    suspend fun activeTripId(): Long?
}
