package com.seifa.trip

import androidx.room.Entity
import androidx.room.PrimaryKey

enum class TripStatus {
    ACTIVE,
    COMPLETED,
    SOLO,
    ESCALATED
}

/**
 * Trip Entity (Room) - Extended from Phase 2
 * Represents a single trip with drive detection and escalation state
 *
 * Phase 2 fields: id, startTime, endTime, location, status
 * Phase 3 additions: escalation fields, child tracking, safety circle
 */
@Entity(tableName = "trips")
data class Trip(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,

    // Phase 2 fields (existing)
    val startTime: Long,
    val endTime: Long? = null,
    val startLat: Double,
    val startLon: Double,
    val endLat: Double? = null,
    val endLon: Double? = null,
    val status: TripStatus = TripStatus.ACTIVE,

    // Phase 3 additions: Escalation state
    val escalationLevel: Int = 0, // 0-5
    val childLeftVehicle: Boolean = false,
    val childMarkedSafe: Boolean = false,
    val safetyCircleNotified: Boolean = false,

    // Phase 3: Location tracking
    val lastKnownLat: Double? = null,
    val lastKnownLon: Double? = null,
    val lastLocationUpdateTime: Long? = null,

    // Phase 3: Escalation timing
    val childLeftTime: Long? = null, // When walking detected
    val escalationStartTime: Long? = null, // When escalation triggered (Level 1)
    val level1StartTime: Long? = null,
    val level2StartTime: Long? = null,
    val level3StartTime: Long? = null,

    // Phase 3: User actions
    val userConfirmedSafeTime: Long? = null,

    // Phase 3: Solo mode
    val soloModeActive: Boolean = false,

    // Phase 3: Telemetry
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
) {
    fun isActive(): Boolean = status == TripStatus.ACTIVE
    fun hasEscalated(): Boolean = escalationLevel > 0
    fun getDurationMs(): Long {
        val end = endTime ?: System.currentTimeMillis()
        return end - startTime
    }
    fun getEscalationDurationMs(): Long {
        val start = escalationStartTime ?: return 0L
        val end = userConfirmedSafeTime ?: System.currentTimeMillis()
        return end - start
    }
}
