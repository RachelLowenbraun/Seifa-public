package com.seifa.safety.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * One end-of-drive safety check, kept after it's resolved so the pilot can
 * answer: how long after the stop did the trigger fire, which trigger,
 * how far did escalation get, how was it resolved, and how good was the
 * vehicle position. Enums are stored by name so rows stay readable in a
 * database export.
 */
@Entity(tableName = "safety_sessions", indices = [Index("resolvedAtMs")])
data class SafetySessionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val tripId: Long?,
    val stoppedAtMs: Long,
    val confirmedStopAtMs: Long,
    val stopSignal: String,
    val vehicleLat: Double?,
    val vehicleLon: Double?,
    val vehicleAccuracyM: Float?,
    val vehicleFixedAtMs: Long?,
    val vehicleSampleCount: Int?,
    val solo: Boolean,
    val stage: String,
    val stageEndsAtMs: Long?,
    val trigger: String?,
    val triggeredAtMs: Long?,
    val triggerDistanceM: Float?,
    val circleAlertedAtMs: Long?,
    val lastDriverDistanceM: Float?,
    val lastDriverOnFoot: Boolean,
    val resolvedAtMs: Long? = null,
    val resolution: String? = null,
    val confirmSource: String? = null
)

/** Pilot telemetry: one row per meaningful event (drive start, stop, trigger, stage, SMS...). */
@Entity(tableName = "journey_events", indices = [Index("atMs"), Index("sessionId")])
data class JourneyEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val atMs: Long,
    val type: String,
    val detail: String,
    val tripId: Long?,
    val sessionId: Long?
)

@Entity(tableName = "safety_contacts")
data class SafetyContactEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val phone: String,
    val sortOrder: Int
)
