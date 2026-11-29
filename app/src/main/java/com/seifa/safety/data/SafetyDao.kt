package com.seifa.safety.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface SafetyDao {

    // ---- sessions ----

    @Insert
    suspend fun insertSession(session: SafetySessionEntity): Long

    @Update
    suspend fun updateSession(session: SafetySessionEntity)

    @Query("SELECT * FROM safety_sessions WHERE id = :id")
    suspend fun getSession(id: Long): SafetySessionEntity?

    @Query("SELECT * FROM safety_sessions WHERE resolvedAtMs IS NULL ORDER BY id DESC LIMIT 1")
    suspend fun getOpenSession(): SafetySessionEntity?

    /** Older checks left open by a crash are closed when a new one starts, so only one is ever open. */
    @Query("UPDATE safety_sessions SET resolvedAtMs = :atMs, resolution = 'ABANDONED' WHERE resolvedAtMs IS NULL AND id != :keepId")
    suspend fun closeOtherOpenSessions(keepId: Long, atMs: Long)

    @Query("SELECT * FROM safety_sessions ORDER BY id DESC LIMIT :limit")
    fun observeRecentSessions(limit: Int = 50): Flow<List<SafetySessionEntity>>

    // ---- telemetry ----

    @Insert
    suspend fun insertEvent(event: JourneyEventEntity)

    @Query("SELECT * FROM journey_events ORDER BY id DESC LIMIT :limit")
    suspend fun recentEvents(limit: Int = 500): List<JourneyEventEntity>

    @Query("SELECT * FROM journey_events ORDER BY id ASC")
    suspend fun allEvents(): List<JourneyEventEntity>

    // ---- contacts ----

    @Insert
    suspend fun insertContact(contact: SafetyContactEntity): Long

    @Query("DELETE FROM safety_contacts WHERE id = :id")
    suspend fun deleteContact(id: Long)

    @Query("SELECT * FROM safety_contacts ORDER BY sortOrder, id")
    suspend fun contacts(): List<SafetyContactEntity>

    @Query("SELECT * FROM safety_contacts ORDER BY sortOrder, id")
    fun observeContacts(): Flow<List<SafetyContactEntity>>

    @Query("SELECT COUNT(*) FROM safety_contacts")
    suspend fun contactCount(): Int
}
