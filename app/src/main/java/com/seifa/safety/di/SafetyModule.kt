package com.seifa.safety.di

import android.util.Log
import com.seifa.safety.SafetyCoordinator
import com.seifa.safety.data.RoomSafetyStore
import com.seifa.safety.data.RoomTelemetryLog
import com.seifa.safety.notify.AndroidWakeHolder
import com.seifa.safety.notify.DriverAlertNotifier
import com.seifa.safety.notify.CombinedSafetyCircleGateway
import com.seifa.trip.TripRepository
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * Wires the plain-Kotlin [SafetyCoordinator] to its Android
 * implementations. One coordinator per process: the background worker,
 * the floating button, the alert screen and notification buttons all
 * talk to the same instance.
 */
@Module
@InstallIn(SingletonComponent::class)
object SafetyModule {

    @Provides
    @Singleton
    fun provideSafetyCoordinator(
        tripRepository: TripRepository,
        store: RoomSafetyStore,
        alerts: DriverAlertNotifier,
        circle: CombinedSafetyCircleGateway,
        telemetry: RoomTelemetryLog,
        wake: AndroidWakeHolder
    ): SafetyCoordinator = SafetyCoordinator(
        tripRepository = tripRepository,
        store = store,
        alerts = alerts,
        circle = circle,
        telemetry = telemetry,
        wake = wake,
        onError = { what, error -> Log.e("SafetyCoordinator", "Failed to $what", error) }
    )
}
