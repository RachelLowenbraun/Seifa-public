package com.seifa.trip

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.seifa.location.LatLng
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Integration tests for RoomTripRepository
 * Tests database operations with real Room database (in-memory for tests)
 *
 * Uses ApplicationProvider to get test application context
 * All tests are suspend functions using runTest{}
 */
class TripRepositoryTest {

    private lateinit var database: SeifaDatabase
    private lateinit var repository: RoomTripRepository
    private lateinit var tripDao: TripDao

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = SeifaDatabase.getTestInstance(context)
        tripDao = database.tripDao()
        repository = RoomTripRepository(tripDao, database.safetyDao())
    }

    @After
    fun cleanup() {
        database.close()
    }

    // ==================== Trip Lifecycle ====================

    @Test
    fun testStartTrip() = runTest {
        val location = LatLng(37.7749, -122.4194)
        val tripId = repository.startTrip(location, System.currentTimeMillis())

        assertNotNull(tripId)
        assertEquals(1L, tripId)
    }

    @Test
    fun testStartTrip_MultiplePersists() = runTest {
        val location = LatLng(37.7749, -122.4194)
        val tripId1 = repository.startTrip(location, System.currentTimeMillis())
        val tripId2 = repository.startTrip(location, System.currentTimeMillis() + 1000)

        assertEquals(1L, tripId1)
        assertEquals(2L, tripId2)
    }

    @Test
    fun testEndTrip() = runTest {
        val startLocation = LatLng(37.7749, -122.4194)
        val tripId = repository.startTrip(startLocation, System.currentTimeMillis())

        val endLocation = LatLng(37.7759, -122.4184)
        repository.endTrip(tripId, endLocation, System.currentTimeMillis() + 300000)

        val trip = tripDao.getTripById(tripId)
        assertNotNull(trip)
        assertEquals(TripStatus.COMPLETED, trip?.status)
        assertEquals(37.7759, trip?.endLat)
        assertEquals(-122.4184, trip?.endLon)
    }

    @Test
    fun testActiveTripId_NoActiveTrip() = runTest {
        val activeTripId = repository.activeTripId()
        assertNull(activeTripId)
    }

    @Test
    fun testActiveTripId_WithActiveTrip() = runTest {
        val location = LatLng(37.7749, -122.4194)
        val tripId = repository.startTrip(location, System.currentTimeMillis())

        val activeTripId = repository.activeTripId()
        assertEquals(tripId, activeTripId)
    }

    @Test
    fun testActiveTripId_AfterCompletion() = runTest {
        val startLocation = LatLng(37.7749, -122.4194)
        val tripId = repository.startTrip(startLocation, System.currentTimeMillis())

        val endLocation = LatLng(37.7759, -122.4184)
        repository.endTrip(tripId, endLocation, System.currentTimeMillis() + 300000)

        val activeTripId = repository.activeTripId()
        assertNull(activeTripId)
    }

    // ==================== Event Recording ====================

    @Test
    fun testRecordEvent_WithTrip() = runTest {
        val location = LatLng(37.7749, -122.4194)
        val tripId = repository.startTrip(location, System.currentTimeMillis())

        val timestamp = System.currentTimeMillis()
        repository.recordEvent(tripId, "Test event", timestamp)

        val trip = tripDao.getTripById(tripId)
        assertNotNull(trip)
    }

    @Test
    fun testRecordEvent_WithoutTrip() = runTest {
        val timestamp = System.currentTimeMillis()
        // Should not crash when tripId is null
        repository.recordEvent(null, "Test event without trip", timestamp)
    }

    // ==================== Database Operations ====================

    @Test
    fun testGetAllTrips() = runTest {
        val location = LatLng(37.7749, -122.4194)
        repository.startTrip(location, System.currentTimeMillis())
        repository.startTrip(location, System.currentTimeMillis() + 1000)

        val allTrips = tripDao.getAllTrips()
        assertEquals(2, allTrips.size)
    }

    @Test
    fun testGetCompletedTrips() = runTest {
        val location = LatLng(37.7749, -122.4194)
        val tripId1 = repository.startTrip(location, System.currentTimeMillis())
        val tripId2 = repository.startTrip(location, System.currentTimeMillis() + 1000)

        // Complete only first trip
        val endLocation = LatLng(37.7759, -122.4184)
        repository.endTrip(tripId1, endLocation, System.currentTimeMillis() + 300000)

        val completedTrips = tripDao.getCompletedTrips(10)
        assertEquals(1, completedTrips.size)
        assertEquals(tripId1, completedTrips[0].id)
    }

    @Test
    fun testGetTotalTripCount() = runTest {
        val location = LatLng(37.7749, -122.4194)
        repository.startTrip(location, System.currentTimeMillis())
        repository.startTrip(location, System.currentTimeMillis() + 1000)
        repository.startTrip(location, System.currentTimeMillis() + 2000)

        val totalCount = tripDao.getTotalTripCount()
        assertEquals(3, totalCount)
    }

    // ==================== Escalation Operations ====================

    @Test
    fun testUpdateEscalationLevel() = runTest {
        val location = LatLng(37.7749, -122.4194)
        val tripId = repository.startTrip(location, System.currentTimeMillis())

        val timestamp = System.currentTimeMillis()
        tripDao.updateEscalationLevel(tripId, 2, timestamp)

        val trip = tripDao.getTripById(tripId)
        assertNotNull(trip)
        assertEquals(2, trip?.escalationLevel)
    }

    @Test
    fun testGetEscalatedTrips() = runTest {
        val location = LatLng(37.7749, -122.4194)
        val tripId1 = repository.startTrip(location, System.currentTimeMillis())
        val tripId2 = repository.startTrip(location, System.currentTimeMillis() + 1000)

        // Escalate only first trip
        tripDao.updateEscalationLevel(tripId1, 1, System.currentTimeMillis())

        val escalatedTrips = tripDao.getEscalatedTrips()
        assertEquals(1, escalatedTrips.size)
        assertEquals(tripId1, escalatedTrips[0].id)
    }

    @Test
    fun testGetEscalatedTripCount() = runTest {
        val location = LatLng(37.7749, -122.4194)
        val tripId1 = repository.startTrip(location, System.currentTimeMillis())
        val tripId2 = repository.startTrip(location, System.currentTimeMillis() + 1000)

        tripDao.updateEscalationLevel(tripId1, 1, System.currentTimeMillis())
        tripDao.updateEscalationLevel(tripId2, 2, System.currentTimeMillis())

        val count = tripDao.getEscalatedTripCount()
        assertEquals(2, count)
    }

    @Test
    fun testGetAverageEscalationLevel() = runTest {
        val location = LatLng(37.7749, -122.4194)
        val tripId1 = repository.startTrip(location, System.currentTimeMillis())
        val tripId2 = repository.startTrip(location, System.currentTimeMillis() + 1000)

        tripDao.updateEscalationLevel(tripId1, 2, System.currentTimeMillis())
        tripDao.updateEscalationLevel(tripId2, 4, System.currentTimeMillis())

        val avgLevel = tripDao.getAverageEscalationLevel()
        assertNotNull(avgLevel)
        // getAverageEscalationLevel() returns Float; kotlin.test.assertEquals's
        // delta-comparison overload only exists for Double.
        assertEquals(3.0, avgLevel!!.toDouble(), 0.1)
    }

    // ==================== Child State Operations ====================

    @Test
    fun testMarkChildLeftVehicle() = runTest {
        val location = LatLng(37.7749, -122.4194)
        val tripId = repository.startTrip(location, System.currentTimeMillis())

        val timestamp = System.currentTimeMillis()
        tripDao.markChildLeftVehicle(tripId, timestamp)

        val trip = tripDao.getTripById(tripId)
        assertNotNull(trip)
        assertEquals(true, trip?.childLeftVehicle)
        assertEquals(timestamp, trip?.childLeftTime)
    }

    @Test
    fun testMarkChildSafe() = runTest {
        val location = LatLng(37.7749, -122.4194)
        val tripId = repository.startTrip(location, System.currentTimeMillis())

        tripDao.markChildLeftVehicle(tripId, System.currentTimeMillis())

        val timestamp = System.currentTimeMillis() + 5000
        tripDao.markChildSafe(tripId, timestamp)

        val trip = tripDao.getTripById(tripId)
        assertNotNull(trip)
        assertEquals(true, trip?.childMarkedSafe)
        assertEquals(timestamp, trip?.userConfirmedSafeTime)
    }

    // ==================== Location Operations ====================

    @Test
    fun testUpdateTripLocation() = runTest {
        val location = LatLng(37.7749, -122.4194)
        val tripId = repository.startTrip(location, System.currentTimeMillis())

        val newLat = 37.7759
        val newLon = -122.4184
        val timestamp = System.currentTimeMillis()
        tripDao.updateTripLocation(tripId, newLat, newLon, timestamp)

        val trip = tripDao.getTripById(tripId)
        assertNotNull(trip)
        assertEquals(newLat, trip?.lastKnownLat)
        assertEquals(newLon, trip?.lastKnownLon)
        assertEquals(timestamp, trip?.lastLocationUpdateTime)
    }

    // ==================== Safety Circle Operations ====================

    @Test
    fun testMarkSafetyCircleNotified() = runTest {
        val location = LatLng(37.7749, -122.4194)
        val tripId = repository.startTrip(location, System.currentTimeMillis())

        tripDao.markSafetyCircleNotified(tripId, System.currentTimeMillis())

        val trip = tripDao.getTripById(tripId)
        assertNotNull(trip)
        assertEquals(true, trip?.safetyCircleNotified)
    }

    @Test
    fun testGetTripsWithNotifications() = runTest {
        val location = LatLng(37.7749, -122.4194)
        val tripId1 = repository.startTrip(location, System.currentTimeMillis())
        val tripId2 = repository.startTrip(location, System.currentTimeMillis() + 1000)

        tripDao.markSafetyCircleNotified(tripId1, System.currentTimeMillis())

        val tripsWithNotifications = tripDao.getTripsWithNotifications()
        assertEquals(1, tripsWithNotifications.size)
        assertEquals(tripId1, tripsWithNotifications[0].id)
    }

    // ==================== Solo Mode Operations ====================

    @Test
    fun testActivateSoloMode() = runTest {
        val location = LatLng(37.7749, -122.4194)
        val tripId = repository.startTrip(location, System.currentTimeMillis())

        tripDao.activateSoloMode(tripId, System.currentTimeMillis())

        val trip = tripDao.getTripById(tripId)
        assertNotNull(trip)
        assertEquals(true, trip?.soloModeActive)
        assertEquals(TripStatus.SOLO, trip?.status)
    }

    @Test
    fun testGetSoloModeTrips() = runTest {
        val location = LatLng(37.7749, -122.4194)
        val tripId1 = repository.startTrip(location, System.currentTimeMillis())
        val tripId2 = repository.startTrip(location, System.currentTimeMillis() + 1000)

        tripDao.activateSoloMode(tripId1, System.currentTimeMillis())

        val soloTrips = tripDao.getSoloModeTrips()
        assertEquals(1, soloTrips.size)
        assertEquals(tripId1, soloTrips[0].id)
    }

    // ==================== Date Range Operations ====================

    @Test
    fun testGetTripsByDateRange() = runTest {
        val location = LatLng(37.7749, -122.4194)
        val now = System.currentTimeMillis()

        val tripId1 = repository.startTrip(location, now)
        val tripId2 = repository.startTrip(location, now + 10000)
        val tripId3 = repository.startTrip(location, now + 20000)

        val tripsInRange = tripDao.getTripsByDateRange(now + 5000, now + 15000)
        assertEquals(1, tripsInRange.size)
        assertEquals(tripId2, tripsInRange[0].id)
    }

    // ==================== Statistics ====================

    @Test
    fun testGetCompletedTripCount() = runTest {
        val location = LatLng(37.7749, -122.4194)
        val tripId1 = repository.startTrip(location, System.currentTimeMillis())
        val tripId2 = repository.startTrip(location, System.currentTimeMillis() + 1000)

        val endLocation = LatLng(37.7759, -122.4184)
        val timestamp = System.currentTimeMillis() + 300000
        repository.endTrip(tripId1, endLocation, timestamp)

        val completedCount = tripDao.getCompletedTripCount()
        assertEquals(1, completedCount)
    }

    @Test
    fun testGetAverageTripDuration() = runTest {
        val location = LatLng(37.7749, -122.4194)
        val startTime = System.currentTimeMillis()
        val tripId1 = repository.startTrip(location, startTime)

        val endLocation = LatLng(37.7759, -122.4184)
        repository.endTrip(tripId1, endLocation, startTime + 60000) // 60 seconds

        val avgDuration = tripDao.getAverageTripDurationMs()
        assertNotNull(avgDuration)
        assertEquals(60000.0, avgDuration!!, 100.0)
    }

    // ==================== Cleanup Operations ====================

    @Test
    fun testDeleteOldCompletedTrips() = runTest {
        val location = LatLng(37.7749, -122.4194)
        val now = System.currentTimeMillis()

        val tripId1 = repository.startTrip(location, now - 100000)
        val tripId2 = repository.startTrip(location, now)

        val endLocation = LatLng(37.7759, -122.4184)
        repository.endTrip(tripId1, endLocation, now - 50000)
        repository.endTrip(tripId2, endLocation, now + 50000)

        // Delete trips completed before now - 10000
        tripDao.deleteOldCompletedTrips(now - 10000)

        val remaining = tripDao.getAllTrips()
        assertEquals(1, remaining.size)
        assertEquals(tripId2, remaining[0].id)
    }
}
