package com.seifa.trip

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

/**
 * Trip Data Access Object (DAO)
 * Provides all database operations for Trip entities
 * Used by TripRepository
 */
@Dao
interface TripDao {

    // ==================== CRUD Operations ====================

    @Insert
    suspend fun insertTrip(trip: Trip): Long

    @Update
    suspend fun updateTrip(trip: Trip)

    @Delete
    suspend fun deleteTrip(trip: Trip)

    // ==================== Basic Queries ====================

    @Query("SELECT * FROM trips WHERE id = :tripId LIMIT 1")
    suspend fun getTripById(tripId: Long): Trip?

    @Query("SELECT * FROM trips WHERE status = 'ACTIVE' ORDER BY startTime DESC LIMIT 1")
    suspend fun getActiveTrip(): Trip?

    @Query("SELECT * FROM trips WHERE status = 'ACTIVE' ORDER BY startTime DESC LIMIT 1")
    fun observeActiveTrip(): Flow<Trip?>

    @Query("SELECT * FROM trips ORDER BY startTime DESC")
    suspend fun getAllTrips(): List<Trip>

    @Query("SELECT * FROM trips ORDER BY startTime DESC")
    fun observeAllTrips(): Flow<List<Trip>>

    // ==================== Escalation Queries ====================

    @Query("SELECT * FROM trips WHERE escalationLevel > 0 ORDER BY startTime DESC")
    suspend fun getEscalatedTrips(): List<Trip>

    @Query("SELECT * FROM trips WHERE escalationLevel > 0")
    fun observeEscalatedTrips(): Flow<List<Trip>>

    @Query("SELECT COUNT(*) FROM trips WHERE escalationLevel > 0")
    suspend fun getEscalatedTripCount(): Int

    @Query("SELECT AVG(CAST(escalationLevel AS FLOAT)) FROM trips WHERE escalationLevel > 0")
    suspend fun getAverageEscalationLevel(): Float?

    // ==================== Safety Circle Queries ====================

    @Query("SELECT * FROM trips WHERE safetyCircleNotified = 1 ORDER BY startTime DESC")
    suspend fun getTripsWithNotifications(): List<Trip>

    @Query("SELECT COUNT(*) FROM trips WHERE safetyCircleNotified = 1")
    suspend fun getSafetyCircleNotificationCount(): Int

    // ==================== Solo Mode Queries ====================

    @Query("SELECT * FROM trips WHERE soloModeActive = 1 ORDER BY startTime DESC")
    suspend fun getSoloModeTrips(): List<Trip>

    @Query("SELECT COUNT(*) FROM trips WHERE soloModeActive = 1")
    suspend fun getSoloModeTripCount(): Int

    // ==================== Date Range Queries ====================

    @Query("SELECT * FROM trips WHERE startTime >= :startMs AND startTime <= :endMs ORDER BY startTime DESC")
    suspend fun getTripsByDateRange(startMs: Long, endMs: Long): List<Trip>

    @Query("SELECT * FROM trips WHERE status = 'COMPLETED' ORDER BY startTime DESC LIMIT :limit")
    suspend fun getCompletedTrips(limit: Int = 100): List<Trip>

    // ==================== Update Operations ====================

    @Query("UPDATE trips SET escalationLevel = :level, updatedAt = :timestamp WHERE id = :tripId")
    suspend fun updateEscalationLevel(tripId: Long, level: Int, timestamp: Long = System.currentTimeMillis())

    @Query("UPDATE trips SET status = :status, updatedAt = :timestamp WHERE id = :tripId")
    suspend fun updateTripStatus(tripId: Long, status: TripStatus, timestamp: Long = System.currentTimeMillis())

    @Query("UPDATE trips SET childLeftVehicle = 1, childLeftTime = :timestamp, updatedAt = :timestamp WHERE id = :tripId")
    suspend fun markChildLeftVehicle(tripId: Long, timestamp: Long = System.currentTimeMillis())

    @Query("UPDATE trips SET childMarkedSafe = 1, userConfirmedSafeTime = :timestamp, updatedAt = :timestamp WHERE id = :tripId")
    suspend fun markChildSafe(tripId: Long, timestamp: Long = System.currentTimeMillis())

    @Query("UPDATE trips SET safetyCircleNotified = 1, updatedAt = :timestamp WHERE id = :tripId")
    suspend fun markSafetyCircleNotified(tripId: Long, timestamp: Long = System.currentTimeMillis())

    @Query("UPDATE trips SET lastKnownLat = :lat, lastKnownLon = :lon, lastLocationUpdateTime = :timestamp, updatedAt = :timestamp WHERE id = :tripId")
    suspend fun updateTripLocation(tripId: Long, lat: Double, lon: Double, timestamp: Long = System.currentTimeMillis())

    @Query("UPDATE trips SET soloModeActive = 1, status = 'SOLO', updatedAt = :timestamp WHERE id = :tripId")
    suspend fun activateSoloMode(tripId: Long, timestamp: Long = System.currentTimeMillis())

    @Query("UPDATE trips SET escalationStartTime = :timestamp, updatedAt = :timestamp WHERE id = :tripId")
    suspend fun setEscalationStartTime(tripId: Long, timestamp: Long = System.currentTimeMillis())

    // ==================== End Trip ====================

    @Query("UPDATE trips SET endTime = :endTime, status = 'COMPLETED', endLat = :lat, endLon = :lon, updatedAt = :timestamp WHERE id = :tripId")
    suspend fun endTrip(tripId: Long, lat: Double, lon: Double, endTime: Long, timestamp: Long = System.currentTimeMillis())

    // ==================== Statistics ====================

    @Query("SELECT COUNT(*) FROM trips")
    suspend fun getTotalTripCount(): Int

    @Query("SELECT COUNT(*) FROM trips WHERE status = 'COMPLETED'")
    suspend fun getCompletedTripCount(): Int

    @Query("SELECT AVG(CAST(endTime - startTime AS FLOAT)) FROM trips WHERE status = 'COMPLETED'")
    suspend fun getAverageTripDurationMs(): Double?

    // ==================== Cleanup ====================

    @Query("DELETE FROM trips WHERE status = 'COMPLETED' AND endTime IS NOT NULL AND endTime < :beforeMs")
    suspend fun deleteOldCompletedTrips(beforeMs: Long)

    @Query("DELETE FROM trips")
    suspend fun deleteAllTrips()
}
