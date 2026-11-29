# Phase 3 Integration: DriveMonitoringWorker Patch

## File: `app/src/main/java/com/seifa/service/background/DriveMonitoringWorker.kt`

### Step 1: Update Constructor to Inject EscalationManager

**FIND** (current constructor):
```kotlin
@HiltWorker
class DriveMonitoringWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val tripRepository: TripRepository,
    private val driveDetectionEngine: DriveDetectionEngine
) : CoroutineWorker(context, params) {
```

**REPLACE WITH**:
```kotlin
@HiltWorker
class DriveMonitoringWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val tripRepository: TripRepository,
    private val driveDetectionEngine: DriveDetectionEngine,
    private val escalationManager: EscalationManager  // ← ADD THIS
) : CoroutineWorker(context, params) {
```

**Also add these imports** at the top of the file:
```kotlin
import com.seifa.escalation.EscalationManager
import com.seifa.escalation.IEscalationListener
```

---

### Step 2: Register EscalationManager as Event Listener

**FIND** (inside `doWork()` or initialization, wherever the worker sets up):
```kotlin
override suspend fun doWork(): Result = withContext(Dispatchers.Default) {
    // ... existing code ...
}
```

**ADD** this initialization (before or at start of doWork):
```kotlin
override suspend fun doWork(): Result = withContext(Dispatchers.Default) {
    // Register escalation listener to handle events
    escalationManager.addListener(object : IEscalationListener {
        override suspend fun onEvent(event: EscalationEvent) {
            // Phase 3.5: Update UI, send notifications, etc.
            // For now, just log events
            when (event) {
                is EscalationEvent.ChildLeftVehicle -> {
                    Log.d("DriveMonitor", "Child left vehicle: trip ${event.tripId}")
                }
                is EscalationEvent.EscalationStarted -> {
                    Log.d("DriveMonitor", "Escalation started: level ${event.state.level}, trigger ${event.trigger}")
                }
                is EscalationEvent.EscalationLevelChanged -> {
                    Log.d("DriveMonitor", "Level changed: ${event.previousLevel} → ${event.newLevel}")
                }
                is EscalationEvent.SafetyCircleNotified -> {
                    Log.d("DriveMonitor", "Safety circle notified at level ${event.level}")
                }
                is EscalationEvent.ChildMarkedSafe -> {
                    Log.d("DriveMonitor", "Child marked safe")
                }
                is EscalationEvent.SoloModeActivated -> {
                    Log.d("DriveMonitor", "Solo mode activated")
                }
                is EscalationEvent.TripEnded -> {
                    Log.d("DriveMonitor", "Trip ended")
                }
                is EscalationEvent.LocationUpdate -> {
                    // Too frequent to log; handled by escalation manager
                }
            }
        }
    })
    
    // ... rest of doWork() ...
}
```

**Also add import**:
```kotlin
import com.seifa.escalation.EscalationEvent
import android.util.Log
```

---

### Step 3: Hook EscalationManager on Key Events

**FIND** where `DriveDetectionEngine` callbacks are handled. Look for methods like:
- `onChildLeftVehicle()`
- `onLocationUpdate()`
- `onTripEnded()`
- Or where these events are received

**For each event, ADD escalation manager calls**:

#### If DriveDetectionEngine emits ChildLeftVehicle event:
```kotlin
// EXISTING CODE (example)
val childLeftEvent = driveDetectionEngine.getLatestChildLeft()

// ADD THIS:
if (childLeftEvent != null) {
    val activeTripId = tripRepository.activeTripId()
    if (activeTripId != null) {
        escalationManager.onChildLeftVehicle(
            activeTripId,
            childLeftEvent.latitude,
            childLeftEvent.longitude,
            childLeftEvent.vehicleLatitude,
            childLeftEvent.vehicleLongitude
        )
    }
}
```

#### If DriveDetectionEngine emits location updates:
```kotlin
// EXISTING CODE (example)
val latestLocation = driveDetectionEngine.getLatestLocation()

// ADD THIS:
if (latestLocation != null) {
    val activeTripId = tripRepository.activeTripId()
    if (activeTripId != null && driveDetectionEngine.childLeftVehicle) {
        escalationManager.onLocationUpdate(
            activeTripId,
            latestLocation.latitude,
            latestLocation.longitude,
            latestLocation.vehicleLatitude,
            latestLocation.vehicleLongitude
        )
    }
}
```

#### When ending a trip:
```kotlin
// EXISTING CODE (example)
override suspend fun endTrip(tripId: Long) {
    tripRepository.endTrip(tripId, currentLocation, System.currentTimeMillis())
    
    // ADD THIS:
    escalationManager.onTripEnded(tripId)
}
```

---

### Step 4: Wire User Actions (from UI - Phase 3.5)

When the user taps buttons, call escalation manager methods:

```kotlin
// From MainActivity or UI component
// "Child is Safe" button
escalationManager.onChildConfirmedSafe(tripId)

// "Solo Drive" button
escalationManager.activateSoloMode(tripId)
```

---

## Summary of Changes

| Change | Location | Type |
|--------|----------|------|
| Add EscalationManager to constructor | DriveMonitoringWorker | Parameter |
| Register event listener | doWork() initialization | Method |
| Call onChildLeftVehicle() | Activity transition handler | Method call |
| Call onLocationUpdate() | GPS update handler | Method call |
| Call onTripEnded() | Trip completion handler | Method call |
| Call onChildConfirmedSafe() | UI button "Child is Safe" | Method call |
| Call activateSoloMode() | UI button "Solo Drive" | Method call |

---

## Test Verification

After making these changes:

1. **Compile**: `./gradlew build` (should succeed)
2. **Unit tests**: `./gradlew test --tests EscalationManagerTest` (20+ passing)
3. **Integration**: Follow PHASE_3_INTEGRATION_TEST_GUIDE.md manual scenarios

---

## Notes

- **Phase 3.5 UI**: The event listener above just logs. Replace with actual UI updates in Phase 3.5.
- **Error Handling**: Added null checks for `activeTripId()` — if no trip is active, escalation manager won't be called.
- **Thread Safety**: `escalationManager` is @ServiceScoped singleton; safe to call from any thread.
- **Backward Compatibility**: These changes don't affect Phase 2 drive detection logic — just add escalation on top.

---

## Files Modified

1. `app/src/main/java/com/seifa/trip/TripRepositoryModule.kt` — Hilt binding update
2. `app/src/main/java/com/seifa/service/background/DriveMonitoringWorker.kt` — EscalationManager integration

Both ready for commit once you apply the patches above.
