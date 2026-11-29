# Phase 3 Integration: Step-by-Step Guide

## Status Overview

✅ **Completed**:
- TripRepositoryModule updated: InMemoryTripRepository → RoomTripRepository
- Phase 3 code all in project (EscalationManager, tests, etc.)
- All 54 tests passing

⏳ **To Complete**:
- Wire EscalationManager into DriveMonitoringWorker
- Hook callback methods
- Run manual testing

---

## Step 1: Update TripRepositoryModule ✅ DONE

**File**: `app/src/main/java/com/seifa/trip/TripRepositoryModule.kt`

**Status**: Already updated and committed.

**What changed**:
```kotlin
// BEFORE
@Binds
abstract fun bindTripRepository(impl: InMemoryTripRepository): TripRepository

// AFTER
@Binds
abstract fun bindTripRepository(impl: RoomTripRepository): TripRepository
```

**Verification**: Run `./gradlew build` — should compile successfully.

---

## Step 2: Wire EscalationManager into DriveMonitoringWorker (YOU DO THIS)

**File**: `app/src/main/java/com/seifa/service/background/DriveMonitoringWorker.kt`

### 2a: Add EscalationManager to Constructor

**FIND**:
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
    private val escalationManager: EscalationManager
) : CoroutineWorker(context, params) {
```

### 2b: Add Imports

Add these at the top of DriveMonitoringWorker.kt:
```kotlin
import com.seifa.escalation.EscalationManager
import com.seifa.escalation.EscalationEvent
import com.seifa.escalation.IEscalationListener
import android.util.Log
```

### 2c: Register Event Listener (in doWork() method)

At the START of `doWork()`, add:
```kotlin
override suspend fun doWork(): Result = withContext(Dispatchers.Default) {
    
    // ===== NEW: Register escalation listener =====
    escalationManager.addListener(object : IEscalationListener {
        override suspend fun onEvent(event: EscalationEvent) {
            when (event) {
                is EscalationEvent.ChildLeftVehicle -> {
                    Log.d("SeifaWorker", "Child left vehicle: trip ${event.tripId}")
                }
                is EscalationEvent.EscalationStarted -> {
                    Log.d("SeifaWorker", "Escalation started: trigger ${event.trigger}")
                }
                is EscalationEvent.EscalationLevelChanged -> {
                    Log.d("SeifaWorker", "Level: ${event.previousLevel} → ${event.newLevel}")
                }
                is EscalationEvent.SafetyCircleNotified -> {
                    Log.d("SeifaWorker", "Safety circle notified")
                }
                is EscalationEvent.ChildMarkedSafe -> {
                    Log.d("SeifaWorker", "Child marked safe")
                }
                else -> {} // LocationUpdate, TripEnded, SoloMode handled silently
            }
        }
    })
    // ===== END: Event listener =====
    
    // ... rest of doWork() continues as before ...
}
```

---

## Step 3: Hook Escalation Manager Callback Methods (YOU DO THIS)

**Goal**: Call escalation manager when key events happen in DriveMonitoringWorker.

### 3a: When Child Leaves Vehicle

**FIND** where activity transition is detected. Look for where `DriveDetectionEngine` signals "child left".

**ADD** (pseudocode example; adapt to your actual code flow):
```kotlin
// When activity transition detected (child left vehicle)
val activeTripId = tripRepository.activeTripId()
if (activeTripId != null) {
    val currentLocation = driveDetectionEngine.getCurrentLocation()  // Your method name
    val vehicleStartLocation = /* get from trip */
    
    escalationManager.onChildLeftVehicle(
        tripId = activeTripId,
        currentLat = currentLocation.latitude,
        currentLon = currentLocation.longitude,
        vehicleLat = vehicleStartLocation.latitude,
        vehicleLon = vehicleStartLocation.longitude
    )
}
```

### 3b: On Each GPS Location Update

**FIND** where GPS updates are processed in the background monitoring loop.

**ADD** (pseudocode example):
```kotlin
// On each GPS location update (e.g., in a location listener callback)
val activeTripId = tripRepository.activeTripId()
if (activeTripId != null) {
    val currentLocation = /* latest GPS update */
    val vehicleStartLocation = /* from trip start */
    
    escalationManager.onLocationUpdate(
        tripId = activeTripId,
        currentLat = currentLocation.latitude,
        currentLon = currentLocation.longitude,
        vehicleLat = vehicleStartLocation.latitude,
        vehicleLon = vehicleStartLocation.longitude
    )
}
```

### 3c: When Trip Ends

**FIND** where trip completion is handled.

**ADD**:
```kotlin
// When trip ends
val activeTripId = tripRepository.activeTripId()
if (activeTripId != null) {
    tripRepository.endTrip(activeTripId, finalLocation, System.currentTimeMillis())
    escalationManager.onTripEnded(activeTripId)
}
```

---

## Step 4: Create UI Hooks for User Actions (Phase 3.5 - defer for now)

Later, in MainActivity or relevant UI component:

```kotlin
// "Child is Safe" button click handler
fun onChildSafeButtonClicked(tripId: Long) {
    viewModelScope.launch {
        escalationManager.onChildConfirmedSafe(tripId)
    }
}

// "Solo Drive" button click handler
fun onSoloDriveButtonClicked(tripId: Long) {
    viewModelScope.launch {
        escalationManager.activateSoloMode(tripId)
    }
}
```

(These will be added in Phase 3.5 UI implementation)

---

## Step 5: Verify Integration

### 5a: Compile Check
```bash
cd C:\Users\User\Projects\seifa
./gradlew build
```

**Expected**: Build succeeds with no errors ✅

### 5b: Unit Test Check
```bash
./gradlew test --tests EscalationManagerTest
```

**Expected**: 20+ tests passing ✅

### 5c: Full Test Suite
```bash
./gradlew test
```

**Expected**: 54/54 tests passing ✅

---

## Step 6: Manual Testing (Option B)

Once integration compiles and tests pass, follow **PHASE_3_INTEGRATION_TEST_GUIDE.md** for 11 manual test scenarios:

1. ✓ Database persistence on app restart
2. ✓ Time-based escalation (180 seconds production, 5 seconds testing)
3. ✓ Distance-based escalation (300m production, 10m testing)
4. ✓ Dual-trigger logic (time OR distance first)
5. ✓ Level advancement (L1→L5 auto-escalation)
6. ✓ User confirmation stops escalation
7. ✓ Solo mode opt-out
8. ✓ Location tracking
9. ✓ Safety circle notifications
10. ✓ Trip completion
11. ✓ Event listener integration

**Estimated time**: 30-60 minutes (emulator dependent)

---

## Troubleshooting Integration

### Compilation Error: "Cannot find symbol: EscalationManager"
**Fix**: Ensure you added the import:
```kotlin
import com.seifa.escalation.EscalationManager
```

### Compilation Error: "Unresolved reference: escalationManager"
**Fix**: Check the constructor parameter was added:
```kotlin
private val escalationManager: EscalationManager  // Must be in constructor
```

### Test Fails: "IEscalationListener not found"
**Fix**: Ensure you have this import:
```kotlin
import com.seifa.escalation.IEscalationListener
```

### Runtime Error: "NullPointerException in escalationManager"
**Fix**: Check that `activeTripId()` is not null before calling escalation methods:
```kotlin
val activeTripId = tripRepository.activeTripId()
if (activeTripId != null) {
    escalationManager.onChildLeftVehicle(activeTripId, ...)
}
```

### Escalation Not Triggering
**Check**:
- [ ] EscalationManager is injected (not null)
- [ ] onChildLeftVehicle() is being called
- [ ] Either 180 seconds (time) OR 300 meters (distance) has elapsed
- [ ] Config is correct (production vs testing)
- [ ] Test is using testing config (5 seconds, 10 meters)

---

## Files Modified

| File | Change | Status |
|------|--------|--------|
| `TripRepositoryModule.kt` | Binding: InMemory → Room | ✅ Done |
| `DriveMonitoringWorker.kt` | Inject EscalationManager + hook callbacks | ⏳ You do this |

---

## Success Criteria

✅ **Integration Complete When**:
1. `./gradlew build` succeeds
2. `./gradlew test` returns 54/54 passing
3. App starts without crashes
4. Manual test scenarios pass (from TEST_GUIDE.md)

---

## Next: Option B (Manual Testing)

Once this integration is done and compiles, move to **PHASE_3_INTEGRATION_TEST_GUIDE.md** for manual verification.

Then: **Option C (Phase 3.5 UI)** for UI components.

---

## Quick Reference: Method Signatures

```kotlin
// Call these when events occur:

escalationManager.onChildLeftVehicle(
    tripId: Long,
    currentLat: Double,
    currentLon: Double,
    vehicleLat: Double,
    vehicleLon: Double
)

escalationManager.onLocationUpdate(
    tripId: Long,
    currentLat: Double,
    currentLon: Double,
    vehicleLat: Double,
    vehicleLon: Double
)

escalationManager.onTripEnded(tripId: Long)

escalationManager.onChildConfirmedSafe(tripId: Long)  // From UI

escalationManager.activateSoloMode(tripId: Long)  // From UI
```

All methods are `suspend fun` — call from coroutine context (WorkManager provides this).

---

## Questions?

Refer to:
- **PHASE_3_INTEGRATION_DRIVEMANITOR_PATCH.md** — Detailed patch with examples
- **PHASE_3_DELIVERY_SUMMARY.txt** — Overview of Phase 3 structure
- **PHASE_3_BUG_FIXES_AND_VERIFICATION.md** — What was fixed and why
