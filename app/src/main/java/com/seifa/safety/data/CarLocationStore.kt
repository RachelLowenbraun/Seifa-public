package com.seifa.safety.data

import android.content.Context
import com.seifa.journey.VehicleFix
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/** Where Seifa last saved the car, for the "Saved car location" card. */
data class SavedCarLocation(
    val latitude: Double,
    val longitude: Double,
    val accuracyM: Float?,
    /** When the car stopped (or the test started). */
    val atMs: Long,
    val test: Boolean
)

/**
 * Keeps the most recent car location from any check, real or test, so the
 * driver can see afterwards exactly what Seifa saved and would have sent.
 */
@Singleton
class CarLocationStore @Inject constructor(@ApplicationContext context: Context) {
    private val prefs = context.getSharedPreferences("seifa_car_location", Context.MODE_PRIVATE)
    private val _last = MutableStateFlow(read())
    val last: StateFlow<SavedCarLocation?> = _last.asStateFlow()

    fun save(fix: VehicleFix, atMs: Long, test: Boolean) {
        val saved = SavedCarLocation(fix.location.latitude, fix.location.longitude, fix.accuracyM, atMs, test)
        if (saved == _last.value) return
        prefs.edit()
            .putString("lat", fix.location.latitude.toString())
            .putString("lon", fix.location.longitude.toString())
            .putFloat("acc", fix.accuracyM ?: -1f)
            .putLong("at", atMs)
            .putBoolean("test", test)
            .apply()
        _last.value = saved
    }

    private fun read(): SavedCarLocation? {
        val lat = prefs.getString("lat", null)?.toDoubleOrNull() ?: return null
        val lon = prefs.getString("lon", null)?.toDoubleOrNull() ?: return null
        return SavedCarLocation(
            lat, lon,
            prefs.getFloat("acc", -1f).takeIf { it >= 0f },
            prefs.getLong("at", 0L),
            prefs.getBoolean("test", false)
        )
    }
}
