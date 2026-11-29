package com.seifa.safety.data

import android.content.Context
import android.content.SharedPreferences
import com.seifa.journey.StopSignal
import com.seifa.journey.VehicleFix
import com.seifa.location.LatLng
import com.seifa.safety.ConfirmSource
import com.seifa.safety.DriverProfile
import com.seifa.safety.Resolution
import com.seifa.safety.SafetyContact
import com.seifa.safety.SafetySession
import com.seifa.safety.SafetyStage
import com.seifa.safety.SafetyStore
import com.seifa.safety.StoredSession
import com.seifa.safety.TelemetryLog
import com.seifa.rules.SeifaRules
import com.seifa.rules.TestOverrides
import com.seifa.safety.TriggerReason
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private const val PREFS = "seifa_safety"
private const val KEY_SOLO = "solo"
private const val KEY_DEMO = "demo_timings"
private const val KEY_NAME = "driver_name"
private const val KEY_PHONE = "driver_phone"
private const val KEY_MONITORING = "monitoring_enabled"
private const val KEY_TEST_BUFFER = "test_buffer_ms"
private const val KEY_TEST_DISTANCE = "test_walk_away_m"
private const val KEY_TEST_GENTLE = "test_gentle_ms"
private const val KEY_TEST_URGENT = "test_urgent_ms"
private const val KEY_TEST_FINAL = "test_final_ms"
private const val KEY_TEST_STILL = "test_still_ms"

/**
 * Seifa is on by default from the moment it's installed — there is no
 * Start button. Only an explicit switch-off (not offered in the app) would
 * make this false. Read before anything is injected (boot, watchdog).
 */
fun isMonitoringEnabled(context: Context): Boolean =
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_MONITORING, true)

/** Opening the app always means "Seifa on" — clears any old switch-off from earlier test versions. */
fun setMonitoringEnabled(context: Context, enabled: Boolean) {
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_MONITORING, enabled).apply()
}

/** The most Safety Circle contacts Seifa will alert. */
val MAX_SAFETY_CONTACTS: Int get() = SeifaRules.DEFAULT.circle.maxContacts

@Singleton
class RoomSafetyStore @Inject constructor(
    private val dao: SafetyDao,
    private val carLocations: CarLocationStore,
    @ApplicationContext context: Context
) : SafetyStore {

    private fun rememberCar(session: SafetySession) {
        session.vehicle?.let { runCatching { carLocations.save(it, session.stoppedAtMs, session.isTest) } }
    }

    private val prefs: SharedPreferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override suspend fun openSession(session: SafetySession, tripId: Long?): Long {
        rememberCar(session)
        val id = dao.insertSession(session.toEntity(id = 0, tripId = tripId))
        dao.closeOtherOpenSessions(id, session.confirmedStopAtMs)
        return id
    }

    override suspend fun updateSession(id: Long, session: SafetySession) {
        rememberCar(session)
        val existing = dao.getSession(id) ?: return
        dao.updateSession(session.toEntity(id, existing.tripId))
    }

    override suspend fun resolveSession(id: Long, session: SafetySession, resolution: Resolution, source: ConfirmSource?, atMs: Long) {
        val existing = dao.getSession(id) ?: return
        dao.updateSession(
            session.toEntity(id, existing.tripId).copy(
                resolvedAtMs = atMs,
                resolution = resolution.name,
                confirmSource = source?.name
            )
        )
        // Nothing else may stay "open": a leftover row would bring a finished
        // check back after the app restarts.
        dao.closeOtherOpenSessions(id, atMs)
    }

    override suspend fun loadOpenSession(): StoredSession? {
        val row = dao.getOpenSession() ?: return null
        val session = row.toSession() ?: return null
        return StoredSession(row.id, row.tripId, session)
    }

    override fun loadSolo(): Boolean = prefs.getBoolean(KEY_SOLO, false)
    override fun saveSolo(solo: Boolean) = prefs.edit().putBoolean(KEY_SOLO, solo).apply()
    override fun loadDemoTimings(): Boolean = prefs.getBoolean(KEY_DEMO, false)
    override fun saveDemoTimings(enabled: Boolean) = prefs.edit().putBoolean(KEY_DEMO, enabled).apply()
    override fun loadTestOverrides(): TestOverrides = TestOverrides(
        bufferMs = prefs.getLong(KEY_TEST_BUFFER, -1L).takeIf { it > 0 },
        walkAwayDistanceM = prefs.getFloat(KEY_TEST_DISTANCE, -1f).takeIf { it > 0 },
        gentleMs = prefs.getLong(KEY_TEST_GENTLE, -1L).takeIf { it > 0 },
        urgentMs = prefs.getLong(KEY_TEST_URGENT, -1L).takeIf { it > 0 },
        finalMs = prefs.getLong(KEY_TEST_FINAL, -1L).takeIf { it > 0 },
        stillMs = prefs.getLong(KEY_TEST_STILL, -1L).takeIf { it > 0 }
    )

    override fun saveTestOverrides(overrides: TestOverrides) {
        prefs.edit()
            .putLong(KEY_TEST_BUFFER, overrides.bufferMs ?: -1L)
            .putFloat(KEY_TEST_DISTANCE, overrides.walkAwayDistanceM ?: -1f)
            .putLong(KEY_TEST_GENTLE, overrides.gentleMs ?: -1L)
            .putLong(KEY_TEST_URGENT, overrides.urgentMs ?: -1L)
            .putLong(KEY_TEST_FINAL, overrides.finalMs ?: -1L)
            .putLong(KEY_TEST_STILL, overrides.stillMs ?: -1L)
            .apply()
    }

    override fun saveMonitoringEnabled(enabled: Boolean) = prefs.edit().putBoolean(KEY_MONITORING, enabled).apply()
}

/** The driver's own name and phone, used in Safety Circle messages. */
@Singleton
class DriverProfileStore @Inject constructor(@ApplicationContext context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val _profile = MutableStateFlow(read())
    val profile: StateFlow<DriverProfile> = _profile.asStateFlow()

    fun current(): DriverProfile = _profile.value

    fun save(profile: DriverProfile) {
        prefs.edit().putString(KEY_NAME, profile.name.trim()).putString(KEY_PHONE, profile.phone.trim()).apply()
        _profile.value = read()
    }

    private fun read() = DriverProfile(prefs.getString(KEY_NAME, "") ?: "", prefs.getString(KEY_PHONE, "") ?: "")
}

@Singleton
class SafetyContactsRepository @Inject constructor(private val dao: SafetyDao) {

    val contacts: Flow<List<SafetyContact>> = dao.observeContacts().map { rows -> rows.map { it.toContact() } }

    suspend fun current(): List<SafetyContact> = dao.contacts().map { it.toContact() }

    /** Returns the new contact's id, or null when the circle is already full. */
    suspend fun add(name: String, phone: String): Long? {
        val count = dao.contactCount()
        if (count >= MAX_SAFETY_CONTACTS) return null
        return dao.insertContact(SafetyContactEntity(name = name.trim(), phone = phone.trim(), sortOrder = count))
    }

    suspend fun remove(id: Long) = dao.deleteContact(id)

    private fun SafetyContactEntity.toContact() = SafetyContact(id, name, phone)
}

@Singleton
class RoomTelemetryLog @Inject constructor(private val dao: SafetyDao) : TelemetryLog {
    override suspend fun log(atMs: Long, type: String, detail: String, tripId: Long?, sessionId: Long?) {
        dao.insertEvent(JourneyEventEntity(atMs = atMs, type = type, detail = detail, tripId = tripId, sessionId = sessionId))
    }
}

// ==================== mapping ====================

internal fun SafetySession.toEntity(id: Long, tripId: Long?) = SafetySessionEntity(
    id = id,
    tripId = tripId,
    stoppedAtMs = stoppedAtMs,
    confirmedStopAtMs = confirmedStopAtMs,
    stopSignal = stopSignal.name,
    vehicleLat = vehicle?.location?.latitude,
    vehicleLon = vehicle?.location?.longitude,
    vehicleAccuracyM = vehicle?.accuracyM,
    vehicleFixedAtMs = vehicle?.fixedAtMs,
    vehicleSampleCount = vehicle?.sampleCount,
    solo = solo,
    stage = stage.name,
    stageEndsAtMs = stageEndsAtMs,
    trigger = trigger?.name,
    triggeredAtMs = triggeredAtMs,
    triggerDistanceM = triggerDistanceM,
    circleAlertedAtMs = circleAlertedAtMs,
    lastDriverDistanceM = lastDriverDistanceM,
    lastDriverOnFoot = lastDriverOnFoot
)

/** Null if the row can't be read back (e.g. an enum renamed since it was written). */
internal fun SafetySessionEntity.toSession(): SafetySession? = runCatching {
    val vehicle = if (vehicleLat != null && vehicleLon != null) {
        VehicleFix(LatLng(vehicleLat, vehicleLon), vehicleAccuracyM, vehicleFixedAtMs ?: stoppedAtMs, vehicleSampleCount ?: 1)
    } else null
    SafetySession(
        stoppedAtMs = stoppedAtMs,
        confirmedStopAtMs = confirmedStopAtMs,
        stopSignal = StopSignal.valueOf(stopSignal),
        vehicle = vehicle,
        solo = solo,
        stage = SafetyStage.valueOf(stage),
        stageEndsAtMs = stageEndsAtMs,
        trigger = trigger?.let { TriggerReason.valueOf(it) },
        triggeredAtMs = triggeredAtMs,
        triggerDistanceM = triggerDistanceM,
        circleAlertedAtMs = circleAlertedAtMs,
        lastDriverDistanceM = lastDriverDistanceM,
        lastDriverOnFoot = lastDriverOnFoot
    )
}.getOrNull()
