package com.seifa.journey

import com.seifa.location.LatLng
import com.seifa.rules.SeifaRules
import com.seifa.rules.kmh
import com.seifa.rules.minutesMs
import com.seifa.rules.secondsMs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Decides where a journey is: IDLE, DRIVING, STOPPED (undecided) or PARKED
 * (confirmed). All thresholds come from [SeifaRules]; nothing here is a
 * rule of its own.
 *
 * Fed one [JourneySample] per engine tick and returns the [JourneyEvent]s
 * that sample caused (usually none). Pure Kotlin with no clock of its own:
 * every decision uses [JourneySample.timestampMs], so tests replay whole
 * drives deterministically.
 *
 * ### The four phases
 * - **IDLE -> DRIVING** needs two independent signs of a vehicle
 *   ([com.seifa.rules.TripStartRules]): driving speed; or slower speed
 *   with almost no steps / Google "in vehicle"; or a crawl with Google
 *   "in vehicle"; or Seifa's motion engine; or the driver's Activate.
 * - **DRIVING -> STOPPED** when the car stands for a few seconds. This is
 *   undecided: a traffic light, a jam, or the start of parking.
 * - **STOPPED -> DRIVING** silently, when the car moves and nothing
 *   suggests walking ([com.seifa.rules.StoppedRules]).
 * - **STOPPED -> PARKED** when the driver is seen walking, or the car
 *   stays put for the full still time ([com.seifa.rules.ParkingRules]).
 *   Only now does the safety check start.
 * - **PARKED -> DRIVING** when the car drives off; the event says whether
 *   it looks like the same car or a different one.
 *
 * Steps: [JourneySample.stepCount] is null whenever the phone could not
 * confirm an up-to-date total. Unknown is never treated as "no steps".
 */
class JourneyTracker(
    rules: SeifaRules = SeifaRules.DEFAULT
) {
    /** Rules in use. Changed only between journeys, so a decision never switches rules midway. */
    var rules: SeifaRules = rules
        private set

    fun updateRules(newRules: SeifaRules): Boolean {
        if (phase != JourneyPhase.IDLE) return false
        rules = newRules
        accumulator = VehicleFixAccumulator(newRules)
        return true
    }

    var phase: JourneyPhase = JourneyPhase.IDLE
        private set

    /** When the car came to rest (STOPPED or PARKED), else null. */
    var stoppedAtMs: Long? = null
        private set

    /** Best current estimate of where the vehicle is parked, while PARKED. */
    var vehicleFix: VehicleFix? = null
        private set

    /** One line saying what the tracker is waiting for; shown on the testing screen. */
    var status: String = ""
        private set

    private var firstSampleMs: Long? = null
    private var driveStartedAtMs: Long? = null
    private var parkedAtMs: Long? = null

    // ---- IDLE: trip start ----
    private var fastSinceMs: Long? = null
    private var slowSinceMs: Long? = null
    private var slowAnchor: LatLng? = null
    private var slowSteps: Long? = null
    private var crawlAnchor: LatLng? = null
    private var crawlAnchorAccuracyM: Float? = null
    private var crawlAnchorMs: Long? = null
    private var crawlAnchorSteps: Long? = null
    private var crawlInVehicleSeen = false

    // ---- manual start ----
    private var armed = true

    /** False after a manual "Activate" until the vehicle has actually been seen moving. */
    val movementSeen: Boolean get() = armed
    private var manualStartedAtMs: Long? = null
    private var manualAnchor: LatLng? = null
    private var manualAnchorAccuracyM: Float? = null
    private var manualAnchorSteps: Long? = null

    // ---- DRIVING: standstill candidate ----
    private var stationarySinceMs: Long? = null
    private var stationaryAnchor: LatLng? = null
    private var gpsInvalidSinceMs: Long? = null
    private var lastValidLocation: LatLng? = null
    private var lastValidAccuracyM: Float? = null
    private var lastSlowLocation: LatLng? = null
    private var lastSlowAccuracyM: Float? = null
    private var accumulator = VehicleFixAccumulator(rules)

    // ---- STOPPED (undecided) ----
    private var stopPoint: LatLng? = null
    private var stopPointAccuracyM: Float? = null
    private var stepsAtStop: Long? = null
    /** Raw step total at the stop / when last at the car: a rise from here proves walking. */
    private var rawStepsAtStop: Long? = null
    private var rawStepsAtCar: Long? = null
    /** Step totals over the last seconds while STOPPED (time to total), confirmed and raw. */
    private val stepWindow = ArrayDeque<Pair<Long, Long>>()
    private val rawStepWindow = ArrayDeque<Pair<Long, Long>>()
    private var onFootStrongSinceMs: Long? = null
    private var resumeSinceMs: Long? = null
    private var resumeReasonCandidate: ResumeReason? = null
    private var resumeStartLocation: LatLng? = null
    private var movedAwayCount = 0

    // ---- PARKED ----
    private var refining = false
    private var lastDriverPositionMs: Long? = null
    private var lastRefinedEmitMs: Long? = null
    private var lastEmittedFix: VehicleFix? = null
    /** Step total the last time the phone was at the car. */
    private var stepsAtCar: Long? = null
    /** Google said "on foot" (or Android reported walking) since the phone was last at the car. */
    private var footSeenSinceAtCar = false
    /** The driver demonstrably walked far from the car. */
    private var walkedAway = false

    fun onSample(sample: JourneySample): List<JourneyEvent> {
        val events = mutableListOf<JourneyEvent>()
        if (firstSampleMs == null) firstSampleMs = sample.timestampMs
        if (sample.gpsValid && sample.location != null) {
            lastValidLocation = sample.location
            lastValidAccuracyM = sample.accuracyM
        }
        when (phase) {
            JourneyPhase.IDLE -> handleIdle(sample, events)
            JourneyPhase.DRIVING -> handleDriving(sample, events)
            JourneyPhase.STOPPED -> handleStopped(sample, events)
            JourneyPhase.PARKED -> handleParked(sample, events)
        }
        return events
    }

    /** The safety check for this parking is over: forget the journey. */
    fun endJourney() {
        phase = JourneyPhase.IDLE
        resetAll()
        status = "Waiting for a drive"
    }

    /** Rebuilds PARKED after the process was restarted during a check. */
    fun restoreParked(stoppedAtMs: Long, vehicle: VehicleFix?) {
        resetAll()
        phase = JourneyPhase.PARKED
        this.stoppedAtMs = stoppedAtMs
        vehicleFix = vehicle
        lastEmittedFix = vehicle
        stopPoint = vehicle?.location
        stopPointAccuracyM = vehicle?.accuracyM
        refining = false
        status = "Parked (restored)"
    }

    /** Rebuilds DRIVING after a restart in the middle of a drive. */
    fun restoreDriving() {
        resetAll()
        phase = JourneyPhase.DRIVING
        status = "Driving (restored)"
    }

    /**
     * The driver tapped "Activate". Only acts when no journey is in
     * progress. Standstill detection is held back until the vehicle is
     * actually seen moving.
     */
    /**
     * The driver chose "Close" on the floating button while the car was
     * STOPPED: they have arrived and everyone is out. Parking is confirmed
     * on the spot so the stop is recorded like any other. Does nothing
     * unless the car is STOPPED.
     */
    fun parkByDriver(nowMs: Long): List<JourneyEvent> {
        if (phase != JourneyPhase.STOPPED) return emptyList()
        val events = mutableListOf<JourneyEvent>()
        val sample = JourneySample(
            timestampMs = nowMs,
            location = lastValidLocation,
            accuracyM = lastValidAccuracyM,
            gpsValid = lastValidLocation != null,
            speedMps = null
        )
        park(sample, stoppedAtMs ?: nowMs, StopSignal.DRIVER_CLOSED, "driver chose Close on the button", events)
        return events
    }

    fun startManually(nowMs: Long, location: LatLng?): List<JourneyEvent> {
        if (phase != JourneyPhase.IDLE) return emptyList()
        resetAll()
        phase = JourneyPhase.DRIVING
        armed = false
        manualStartedAtMs = nowMs
        driveStartedAtMs = nowMs
        status = "Activated; waiting for the car to move"
        return listOf(JourneyEvent.DriveStarted(nowMs, location ?: lastValidLocation, StartSignal.MANUAL, "driver tapped Activate"))
    }

    // ==================== IDLE: trip start ====================

    private fun handleIdle(sample: JourneySample, events: MutableList<JourneyEvent>) {
        val r = rules.tripStart
        val now = sample.timestampMs
        val speed = sample.speedMps
        val notAPerson = !isOnFoot(sample) && !isOnBike(sample)
        status = "Waiting for a drive"

        if (r.engineVerdictStartsTrip && sample.engineDriving) {
            startDriving(sample, StartSignal.MOTION_FUSION, "motion engine says driving, ${kmh(speed)}", events)
            return
        }

        // Driving speed, held.
        if (sample.gpsValid && speed != null && speed >= r.fastSpeedKmh.kmh && notAPerson) {
            val since = fastSinceMs ?: now.also { fastSinceMs = it }
            val justStarted = now - (firstSampleMs ?: now) <= r.switchOnWindowSeconds.secondsMs
            val hold = if (justStarted) r.fastHoldAfterSwitchOnSeconds else r.fastHoldSeconds
            status = "Driving speed ${kmh(speed)}; ${(now - since) / 1000}/${hold} s"
            if (now - since >= hold.secondsMs) {
                startDriving(sample, StartSignal.FAST_SPEED, "${kmh(speed)} held ${hold} s", events)
                return
            }
        } else {
            fastSinceMs = null
        }

        slowStart(sample)?.let { startDriving(sample, StartSignal.SLOW_SPEED, it, events); return }
        crawlStart(sample)?.let { startDriving(sample, StartSignal.CRAWL, it, events); return }
    }

    /** Slow driving: speed held over real ground, with almost no steps or Google "in vehicle". */
    private fun slowStart(sample: JourneySample): String? {
        val r = rules.tripStart
        val now = sample.timestampMs
        val speed = sample.speedMps
        val location = sample.location.takeIf { sample.gpsValid }
        if (location == null || speed == null || speed < r.slowMinSpeedKmh.kmh || isOnFoot(sample) || isOnBike(sample)) {
            slowSinceMs = null
            slowAnchor = null
            slowSteps = null
            return null
        }
        val since = slowSinceMs ?: run {
            slowSinceMs = now
            slowAnchor = location
            slowSteps = sample.stepCount
            return null
        }
        if (now - since < r.slowHoldSeconds.secondsMs) return null
        val covered = GeoMath.distanceMeters(slowAnchor!!, location).toFloat()
        if (covered < r.slowMinDistanceM) return null
        val steps = stepsBetween(slowSteps, sample.stepCount)
        val vehicleLike = if (steps != null) steps <= r.slowMaxSteps else isInVehicle(sample)
        if (!vehicleLike) {
            // A person (steps), or no way to tell: start a fresh window.
            slowSinceMs = now
            slowAnchor = location
            slowSteps = sample.stepCount
            return null
        }
        return "${kmh(speed)} for ${(now - since) / 1000} s, ${covered.roundToInt()} m, " +
            (if (steps != null) "$steps steps" else "steps unknown, Google in-vehicle")
    }

    /** Heavy traffic: a clear distance inside the window while Google said "in vehicle". */
    private fun crawlStart(sample: JourneySample): String? {
        val r = rules.tripStart
        val location = sample.location.takeIf { sample.gpsValid } ?: return null
        val accuracy = sample.accuracyM ?: return null
        val now = sample.timestampMs
        val anchor = crawlAnchor
        val anchorMs = crawlAnchorMs
        val good = accuracy <= rules.signals.goodGpsAccuracyM
        if (anchor == null || anchorMs == null || now - anchorMs > r.crawlWindowMinutes.minutesMs ||
            isOnFoot(sample) || isOnBike(sample)
        ) {
            if (good) {
                crawlAnchor = location
                crawlAnchorAccuracyM = accuracy
                crawlAnchorMs = now
                crawlAnchorSteps = sample.stepCount
                crawlInVehicleSeen = false
            }
            return null
        }
        if (isInVehicle(sample)) crawlInVehicleSeen = true
        if (!good) return null
        val clear = clearDistance(GeoMath.distanceMeters(anchor, location).toFloat(), accuracy, crawlAnchorAccuracyM)
        if (clear < r.crawlDistanceM) return null
        val steps = stepsBetween(crawlAnchorSteps, sample.stepCount)
        if (steps != null && steps > r.crawlMaxSteps) {
            // Walked: restart the window from here.
            crawlAnchor = location
            crawlAnchorAccuracyM = accuracy
            crawlAnchorMs = now
            crawlAnchorSteps = sample.stepCount
            crawlInVehicleSeen = false
            return null
        }
        val vehicle = if (r.crawlNeedsGoogleInVehicle) crawlInVehicleSeen else (steps != null || crawlInVehicleSeen)
        if (!vehicle) return null
        return "${clear.roundToInt()} m in ${(now - anchorMs) / 1000} s, " +
            (if (steps != null) "$steps steps" else "steps unknown") + ", Google in-vehicle=$crawlInVehicleSeen"
    }

    private fun startDriving(sample: JourneySample, signal: StartSignal, note: String, events: MutableList<JourneyEvent>) {
        resetAll()
        phase = JourneyPhase.DRIVING
        driveStartedAtMs = sample.timestampMs
        status = "Driving"
        events += JourneyEvent.DriveStarted(sample.timestampMs, sample.location.takeIf { sample.gpsValid } ?: lastValidLocation, signal, note)
    }

    // ==================== DRIVING ====================

    private fun handleDriving(sample: JourneySample, events: MutableList<JourneyEvent>) {
        val now = sample.timestampMs
        val location = sample.location.takeIf { sample.gpsValid }
        val speed = sample.speedMps
        // A walking report from before this drive began says nothing about it.
        val reportDuringDrive = (sample.walkingTransitionAtMs ?: 0L) > (driveStartedAtMs ?: Long.MAX_VALUE)
        val onFoot = isOnFoot(sample) || (reportDuringDrive && walkingReportFresh(sample))
        val standstill = rules.stopped.standstillSpeedKmh.kmh
        status = "Driving ${kmh(speed)}"

        if (!armed) {
            val moving = sample.engineDriving ||
                (location != null && speed != null && speed >= rules.stopped.resumeSpeedKmh.kmh && !onFoot) ||
                manualMovedWithVehicle(sample, onFoot)
            if (moving) {
                armed = true
            } else {
                status = "Activated; waiting for the car to move"
                if (now - (manualStartedAtMs ?: now) >= rules.tripStart.manualExpiryMinutes.minutesMs) {
                    phase = JourneyPhase.IDLE
                    resetAll()
                    events += JourneyEvent.ManualStartExpired(now)
                }
                return
            }
        }

        if (location == null) {
            // GPS gone: neither extends nor cancels a standstill.
            val lostSince = gpsInvalidSinceMs ?: now.also { gpsInvalidSinceMs = it }
            val stillInVehicle = sample.engineDriving || isInVehicle(sample)
            if (onFoot) {
                park(sample, stationarySinceMs ?: lostSince, StopSignal.WALKING_DETECTED, "on foot with no GPS", events)
            } else if (!stillInVehicle && now - lostSince >= rules.parking.gpsLostSeconds.secondsMs) {
                park(sample, lostSince, StopSignal.GPS_LOST, "GPS lost ${(now - lostSince) / 1000} s, not in vehicle", events)
            }
            return
        }
        gpsInvalidSinceMs = null

        if (speed != null && speed < rules.stopped.resumeSpeedKmh.kmh) {
            lastSlowLocation = location
            lastSlowAccuracyM = sample.accuracyM
        }

        val standing = speed != null && speed < standstill
        val walkingPace = onFoot && (speed == null || speed < rules.stopped.resumeSpeedKmh.kmh)

        if (standing || walkingPace) {
            if (stationarySinceMs == null) {
                stationarySinceMs = now
                stationaryAnchor = location
                accumulator.reset()
            }
            if (standing && !onFoot) accumulator.add(location, sample.accuracyM, stationaryAnchor!!)
            when {
                // Got out and walked straight away: that is parking.
                walkingPace -> park(sample, stationarySinceMs!!, StopSignal.WALKING_DETECTED, "on foot at ${kmh(speed)}", events)
                now - stationarySinceMs!! >= rules.stopped.standstillSeconds.secondsMs -> enterStopped(sample, events)
            }
        } else {
            stationarySinceMs = null
            stationaryAnchor = null
            accumulator.reset()
        }
    }

    private fun enterStopped(sample: JourneySample, events: MutableList<JourneyEvent>) {
        val stoppedAt = stationarySinceMs ?: sample.timestampMs
        val fix = accumulator.fix(stoppedAt)
        phase = JourneyPhase.STOPPED
        stoppedAtMs = stoppedAt
        stopPoint = fix?.location ?: stationaryAnchor ?: lastValidLocation
        stopPointAccuracyM = fix?.accuracyM ?: lastValidAccuracyM
        stepsAtStop = sample.stepCount
        rawStepsAtStop = sample.stepTotalRaw
        onFootStrongSinceMs = null
        resumeSinceMs = null
        resumeReasonCandidate = null
        movedAwayCount = 0
        status = "Stopped (undecided)"
        events += JourneyEvent.StopCandidate(sample.timestampMs, stoppedAt)
    }

    // ==================== STOPPED (undecided) ====================

    private fun handleStopped(sample: JourneySample, events: MutableList<JourneyEvent>) {
        val p = rules.parking
        val s = rules.stopped
        val now = sample.timestampMs
        val stoppedAt = stoppedAtMs ?: now
        if (stepsAtStop == null) stepsAtStop = sample.stepCount
        if (rawStepsAtStop == null) rawStepsAtStop = sample.stepTotalRaw
        // Steps are judged over the last seconds, not since the stop: walking
        // is a burst of steps, while stray "steps" from bumps in a long jam
        // are spread out and must not add up.
        val windowMs = p.walkingStepsWindowSeconds.secondsMs
        val steps = recentSteps(stepWindow, now, sample.stepCount, windowMs)
        // Steps taken for certain: a rise in the total counts even when the total isn't confirmed current.
        val stepsTaken = listOfNotNull(steps, recentSteps(rawStepWindow, now, sample.stepTotalRaw, windowMs)).maxOrNull()
        val stillLeftS = ((p.stillMinutes.minutesMs - (now - stoppedAt)) / 1000).coerceAtLeast(0)
        status = "Stopped (undecided); parks in ${stillLeftS} s if still" + (steps?.let { ", $it steps" } ?: ", steps unknown")

        // ---- Walking confirms parking (works without GPS: garages). ----
        val report = sample.walkingTransitionAtMs
        if (report != null && report >= stoppedAt - p.walkingReportSlackSeconds.secondsMs) {
            park(sample, stoppedAt, StopSignal.WALKING_DETECTED, "Android walking report ${(now - report) / 1000} s ago", events)
            return
        }
        if (stepsTaken != null && stepsTaken >= p.walkingMinSteps) {
            park(sample, stoppedAt, StopSignal.WALKING_DETECTED, "$stepsTaken steps in ${p.walkingStepsWindowSeconds} s", events)
            return
        }
        val strongOnFoot = sample.activity == MotionActivity.ON_FOOT && sample.activityConfidence >= p.walkingGoogleConfidence
        if (strongOnFoot) {
            val since = onFootStrongSinceMs ?: now.also { onFootStrongSinceMs = it }
            if (now - since >= p.walkingGoogleHoldSeconds.secondsMs) {
                park(sample, stoppedAt, StopSignal.WALKING_DETECTED, "Google on-foot ${sample.activityConfidence}% for ${(now - since) / 1000} s", events)
                return
            }
        } else {
            onFootStrongSinceMs = null
        }

        // ---- Standing long enough confirms parking. ----
        if (now - stoppedAt >= p.stillMinutes.minutesMs) {
            park(sample, stoppedAt, StopSignal.STATIONARY, "still for ${(now - stoppedAt) / 1000} s, no walking seen", events)
            return
        }

        val location = sample.location.takeIf { sample.gpsValid } ?: return
        val speed = sample.speedMps
        val onFoot = isOnFoot(sample) || isOnBike(sample)
        val point = stopPoint
        val distance = point?.let { GeoMath.distanceMeters(it, location).toFloat() }

        // Keep averaging the stop point while the car really stands on it.
        if (!onFoot && speed != null && speed < s.standstillSpeedKmh.kmh && distance != null && distance <= p.positionMaxDriftM) {
            stationaryAnchor?.let { accumulator.add(location, sample.accuracyM, it) }
        }

        if (onFoot) {
            resumeSinceMs = null
            resumeReasonCandidate = null
            movedAwayCount = 0
            return
        }

        // ---- The car moves again: same drive, nothing shown. ----
        val noSteps = steps != null && steps <= s.resumeMaxSteps
        val knowItIsAVehicle = noSteps || isInVehicle(sample)
        val needed = (if (knowItIsAVehicle) s.resumeSpeedKmh else s.resumeSpeedWithoutStepInfoKmh).kmh
        val stepsAllow = steps == null || steps <= s.resumeMaxSteps
        val fastEnough = speed != null && speed >= needed && stepsAllow
        val engineMoving = sample.engineDriving && speed != null && speed >= s.resumeSpeedKmh.kmh && stepsAllow
        if (fastEnough || engineMoving) {
            if (resumeSinceMs == null) {
                resumeSinceMs = now
                resumeReasonCandidate = if (fastEnough) ResumeReason.SPEED else ResumeReason.MOTION_FUSION
            }
            if (now - resumeSinceMs!! >= s.resumeHoldSeconds.secondsMs) {
                continueDrive(now, resumeReasonCandidate ?: ResumeReason.SPEED,
                    "${kmh(speed)} for ${s.resumeHoldSeconds} s, " + (steps?.let { "$it steps" } ?: "steps unknown"), events)
                return
            }
        } else {
            resumeSinceMs = null
            resumeReasonCandidate = null
        }

        // ---- The phone has clearly left the stop point. ----
        val accuracy = sample.accuracyM
        if (distance == null || accuracy == null || accuracy > rules.signals.goodGpsAccuracyM) return
        val clear = clearDistance(distance, accuracy, stopPointAccuracyM)
        if (clear < s.resumeDistanceM) {
            movedAwayCount = 0
            return
        }
        if (++movedAwayCount < 2) return // one GPS jump is not a move
        when {
            noSteps -> continueDrive(now, ResumeReason.VEHICLE_MOVED_NO_STEPS, "${clear.roundToInt()} m clear, $steps steps", events)
            steps == null && isInVehicle(sample) ->
                continueDrive(now, ResumeReason.VEHICLE_MOVED, "${clear.roundToInt()} m clear, steps unknown, Google in-vehicle", events)
            steps == null ->
                // Moved away and nothing says it was the car: assume the driver walked.
                park(sample, stoppedAt, StopSignal.WALKING_DETECTED, "${clear.roundToInt()} m from the stop, steps unknown, not in vehicle", events)
            // else: some steps but not yet enough to call it walking; wait.
        }
    }

    private fun continueDrive(now: Long, reason: ResumeReason, note: String, events: MutableList<JourneyEvent>) {
        val stoppedFor = now - (stoppedAtMs ?: now)
        phase = JourneyPhase.DRIVING
        resetStopState()
        status = "Driving"
        events += JourneyEvent.DriveContinued(now, stoppedFor, reason, note)
    }

    // ==================== PARKED ====================

    private fun park(sample: JourneySample, stoppedAt: Long, signal: StopSignal, note: String, events: MutableList<JourneyEvent>) {
        val now = sample.timestampMs
        val fix = accumulator.fix(stoppedAt) ?: fallbackFix(stoppedAt, signal)
        phase = JourneyPhase.PARKED
        stoppedAtMs = stoppedAt
        vehicleFix = fix
        lastEmittedFix = fix
        if (stationaryAnchor == null) stationaryAnchor = fix?.location
        // Keep refining only while the phone is plausibly still in the car.
        refining = signal == StopSignal.STATIONARY && fix != null
        resumeSinceMs = null
        resumeReasonCandidate = null
        resumeStartLocation = null
        movedAwayCount = 0
        lastDriverPositionMs = null
        lastRefinedEmitMs = null
        parkedAtMs = now
        // Steps already taken while confirming count as walking away from the car.
        stepsAtCar = stepsAtStop ?: sample.stepCount
        rawStepsAtCar = rawStepsAtStop ?: sample.stepTotalRaw
        footSeenSinceAtCar = signal == StopSignal.WALKING_DETECTED
        walkedAway = false
        status = "Parked ($signal)"
        events += JourneyEvent.Parked(now, stoppedAt, fix, signal, note)
    }

    private fun fallbackFix(stoppedAt: Long, signal: StopSignal): VehicleFix? {
        val floor = rules.signals.parkedPositionBestClaimM
        stopPoint?.let { return VehicleFix(it, stopPointAccuracyM?.let { a -> max(a, floor) }, stoppedAt, 1) }
        return when (signal) {
            // Walking: the last slow position is where the car came to rest.
            StopSignal.WALKING_DETECTED -> (lastSlowLocation ?: lastValidLocation)?.let {
                VehicleFix(it, (if (lastSlowLocation != null) lastSlowAccuracyM else lastValidAccuracyM)?.let { a -> max(a, floor) }, stoppedAt, 1)
            }
            // Garage: the last good fix; the car moved a little after it, so never claim it's tight.
            StopSignal.GPS_LOST -> lastValidLocation?.let {
                val loose = rules.signals.parkedPositionMaxAccuracyM
                VehicleFix(it, max(lastValidAccuracyM ?: loose, loose), stoppedAt, 1)
            }
            StopSignal.STATIONARY -> (stationaryAnchor ?: lastValidLocation)?.let { VehicleFix(it, lastValidAccuracyM, stoppedAt, 1) }
            StopSignal.TEST -> null
            // Closed by the driver at a stop: where the car is standing now.
            StopSignal.DRIVER_CLOSED -> (stopPoint ?: stationaryAnchor ?: lastValidLocation)?.let {
                VehicleFix(it, stopPointAccuracyM ?: lastValidAccuracyM, stoppedAt, 1)
            }
        }
    }

    private fun handleParked(sample: JourneySample, events: MutableList<JourneyEvent>) {
        val p = rules.parking
        val now = sample.timestampMs
        val location = sample.location.takeIf { sample.gpsValid } ?: return
        val speed = sample.speedMps
        val onFoot = isOnFoot(sample)
        val onBike = isOnBike(sample)
        val car = vehicleFix?.location ?: stopPoint

        refineVehicle(sample, location, onFoot, events)

        val distance = car?.let { GeoMath.distanceMeters(it, location).toFloat() }
        if (stepsAtCar == null) stepsAtCar = sample.stepCount
        if (rawStepsAtCar == null) rawStepsAtCar = sample.stepTotalRaw
        if (distance != null && distance < p.atCarRadiusM) {
            // Back at the car: what happens next is judged afresh.
            sample.stepCount?.let { stepsAtCar = it }
            sample.stepTotalRaw?.let { rawStepsAtCar = it }
            footSeenSinceAtCar = false
        }
        if (onFoot || walkingReportFresh(sample)) footSeenSinceAtCar = true
        val steps = stepsBetween(stepsAtCar, sample.stepCount)
        val stepsTaken = listOfNotNull(steps, stepsBetween(rawStepsAtCar, sample.stepTotalRaw)).maxOrNull()
        val walking = footSeenSinceAtCar || (stepsTaken != null && stepsTaken > rules.countdown.distanceWalkingMinSteps)
        val trustworthy = (sample.accuracyM ?: Float.MAX_VALUE) <= rules.signals.maxGpsAccuracyM
        if (distance != null && trustworthy && distance >= p.otherVehicleDistanceM && walking) walkedAway = true
        status = "Parked; ${distance?.roundToInt() ?: "?"} m from the car, " +
            (stepsTaken?.let { "$it steps" } ?: "steps unknown") + (if (walking) ", walking" else "")

        if (lastDriverPositionMs == null || now - lastDriverPositionMs!! >= 1_000L) {
            lastDriverPositionMs = now
            events += JourneyEvent.DriverPosition(now, location, sample.accuracyM, distance, onFoot, walking)
        }

        if (onFoot || onBike) {
            resumeSinceMs = null
            resumeReasonCandidate = null
            resumeStartLocation = null
            movedAwayCount = 0
            return
        }

        // ---- Driving off at driving speed. ----
        val fastEnough = speed != null && speed >= p.driveOffSpeedKmh.kmh
        val engineMoving = sample.engineDriving && speed != null && speed >= rules.stopped.resumeSpeedKmh.kmh
        if (fastEnough || engineMoving) {
            if (resumeSinceMs == null) {
                resumeSinceMs = now
                resumeReasonCandidate = if (fastEnough) ResumeReason.SPEED else ResumeReason.MOTION_FUSION
                resumeStartLocation = location
            }
            if (now - resumeSinceMs!! >= p.driveOffHoldSeconds.secondsMs) {
                val startDistance = car?.let { c -> resumeStartLocation?.let { GeoMath.distanceMeters(c, it).toFloat() } }
                driveOff(now, resumeReasonCandidate ?: ResumeReason.SPEED, startDistance, "${kmh(speed)} for ${p.driveOffHoldSeconds} s", events)
                return
            }
        } else {
            resumeSinceMs = null
            resumeReasonCandidate = null
            resumeStartLocation = null
        }

        // ---- Creeping away from the parked spot (never on any sign of walking). ----
        val accuracy = sample.accuracyM
        if (distance == null || accuracy == null || accuracy > rules.signals.goodGpsAccuracyM || walking) {
            movedAwayCount = 0
            return
        }
        val clear = clearDistance(distance, accuracy, vehicleFix?.accuracyM)
        val reason = when {
            clear < p.driveOffDistanceM -> null
            steps != null && steps <= p.driveOffMaxSteps -> ResumeReason.VEHICLE_MOVED_NO_STEPS
            steps == null && isInVehicle(sample) -> ResumeReason.VEHICLE_MOVED
            else -> null
        }
        if (reason == null) {
            movedAwayCount = 0
        } else if (++movedAwayCount >= 2) {
            driveOff(now, reason, 0f, "${clear.roundToInt()} m clear, " + (steps?.let { "$it steps" } ?: "steps unknown, Google in-vehicle"), events)
        }
    }

    private fun driveOff(now: Long, reason: ResumeReason, startDistanceM: Float?, note: String, events: MutableList<JourneyEvent>) {
        val stoppedFor = now - (stoppedAtMs ?: now)
        val otherVehicle = walkedAway && startDistanceM != null && startDistanceM >= rules.parking.otherVehicleDistanceM
        phase = JourneyPhase.DRIVING
        resetAll()
        driveStartedAtMs = now
        status = "Driving"
        events += JourneyEvent.DrivingResumed(now, stoppedFor, reason, otherVehicle, startDistanceM, note)
    }

    private fun refineVehicle(sample: JourneySample, location: LatLng, onFoot: Boolean, events: MutableList<JourneyEvent>) {
        if (!refining) return
        val p = rules.parking
        val stoppedAt = stoppedAtMs ?: return
        val anchor = stationaryAnchor ?: return
        val now = sample.timestampMs
        val speed = sample.speedMps
        val drift = GeoMath.distanceMeters(anchor, location)
        val since = parkedAtMs ?: now
        if (now - since > p.positionAveragingSeconds.secondsMs || onFoot || drift > p.positionMaxDriftM ||
            (speed != null && speed >= rules.stopped.standstillSpeedKmh.kmh)
        ) {
            refining = false
            return
        }
        accumulator.add(location, sample.accuracyM, anchor)
        val fix = accumulator.fix(stoppedAt) ?: return
        vehicleFix = fix
        val previous = lastEmittedFix
        val improved = previous == null ||
            (previous.accuracyM ?: Float.MAX_VALUE) - (fix.accuracyM ?: Float.MAX_VALUE) >= 1f ||
            GeoMath.distanceMeters(previous.location, fix.location) >= 2.0
        if (improved && now - (lastRefinedEmitMs ?: since) >= 5_000L) {
            lastRefinedEmitMs = now
            lastEmittedFix = fix
            events += JourneyEvent.VehicleLocationRefined(now, fix)
        }
    }

    // ==================== helpers ====================

    /** After "Activate": the phone clearly moved from where it was tapped, with few steps. */
    private fun manualMovedWithVehicle(sample: JourneySample, onFoot: Boolean): Boolean {
        val location = sample.location.takeIf { sample.gpsValid } ?: return false
        val accuracy = sample.accuracyM ?: return false
        val good = accuracy <= rules.signals.goodGpsAccuracyM
        if (manualAnchor == null) {
            if (good) {
                manualAnchor = location
                manualAnchorAccuracyM = accuracy
                manualAnchorSteps = sample.stepCount
            }
            return false
        }
        if (onFoot || !good) return false
        val clear = clearDistance(GeoMath.distanceMeters(manualAnchor!!, location).toFloat(), accuracy, manualAnchorAccuracyM)
        if (clear < rules.tripStart.manualArmDistanceM) return false
        val steps = stepsBetween(manualAnchorSteps, sample.stepCount)
        return if (steps != null) steps <= rules.tripStart.crawlMaxSteps else isInVehicle(sample)
    }

    /**
     * How far apart two GPS positions certainly are: the measured distance
     * minus the combined error of both readings.
     */
    private fun clearDistance(measured: Float, accuracyM: Float, otherAccuracyM: Float?): Float {
        val other = otherAccuracyM ?: accuracyM
        return measured - kotlin.math.sqrt(accuracyM * accuracyM + other * other)
    }

    /** Steps taken between two readings; null when either is unknown. */
    /**
     * Steps taken in the last [windowMs], from a running total; null when
     * the total is unknown right now.
     */
    private fun recentSteps(history: ArrayDeque<Pair<Long, Long>>, now: Long, total: Long?, windowMs: Long): Long? {
        if (total == null) {
            history.clear()
            return null
        }
        history.addLast(now to total)
        // Keep one reading at or before the start of the window as the base.
        while (history.size > 1 && history.elementAt(1).first <= now - windowMs) history.removeFirst()
        return (total - history.first().second).coerceAtLeast(0L)
    }

    private fun stepsBetween(base: Long?, now: Long?): Long? =
        if (base != null && now != null) (now - base).coerceAtLeast(0L) else null

    private fun isOnFoot(sample: JourneySample) =
        sample.activity == MotionActivity.ON_FOOT && sample.activityConfidence >= rules.signals.onFootConfidence

    private fun isOnBike(sample: JourneySample) = sample.activity == MotionActivity.ON_BICYCLE

    private fun isInVehicle(sample: JourneySample) =
        sample.activity == MotionActivity.IN_VEHICLE && sample.activityConfidence >= rules.signals.inVehicleConfidence

    private fun walkingReportFresh(sample: JourneySample): Boolean {
        val at = sample.walkingTransitionAtMs ?: return false
        return sample.timestampMs - at in 0..rules.parking.walkingReportFreshSeconds.secondsMs
    }

    private fun kmh(speedMps: Float?): String = speedMps?.let { "${(it * 3.6f).roundToInt()} km/h" } ?: "no speed"

    /** Leaves DRIVING state clean after a temporary stop; the journey itself goes on. */
    private fun resetStopState() {
        stationarySinceMs = null
        stationaryAnchor = null
        gpsInvalidSinceMs = null
        accumulator.reset()
        stoppedAtMs = null
        stopPoint = null
        stopPointAccuracyM = null
        stepsAtStop = null
        rawStepsAtStop = null
        stepWindow.clear()
        rawStepWindow.clear()
        onFootStrongSinceMs = null
        resumeSinceMs = null
        resumeReasonCandidate = null
        resumeStartLocation = null
        movedAwayCount = 0
    }

    private fun resetAll() {
        resetStopState()
        armed = true
        manualStartedAtMs = null
        manualAnchor = null
        manualAnchorAccuracyM = null
        manualAnchorSteps = null
        fastSinceMs = null
        slowSinceMs = null
        slowAnchor = null
        slowSteps = null
        crawlAnchor = null
        crawlAnchorAccuracyM = null
        crawlAnchorMs = null
        crawlAnchorSteps = null
        crawlInVehicleSeen = false
        lastSlowLocation = null
        lastSlowAccuracyM = null
        vehicleFix = null
        refining = false
        lastDriverPositionMs = null
        lastRefinedEmitMs = null
        lastEmittedFix = null
        stepsAtCar = null
        rawStepsAtCar = null
        footSeenSinceAtCar = false
        walkedAway = false
        parkedAtMs = null
    }
}

/**
 * Averages GPS fixes taken while the vehicle sits still into one parked
 * position. Each fix is weighted by 1/accuracy², and fixes worse than
 * [com.seifa.rules.SignalRules.parkedPositionMaxAccuracyM] are ignored.
 *
 * The reported accuracy is deliberately conservative — the best single
 * fix's accuracy — because consecutive GPS errors are correlated, so
 * averaging them does not shrink the error the way independent samples would.
 */
internal class VehicleFixAccumulator(private val rules: SeifaRules) {
    private var weightSum = 0.0
    private var latSum = 0.0
    private var lonSum = 0.0
    private var count = 0
    private var bestAccuracy = Float.MAX_VALUE

    fun reset() {
        weightSum = 0.0; latSum = 0.0; lonSum = 0.0; count = 0; bestAccuracy = Float.MAX_VALUE
    }

    fun add(location: LatLng, accuracyM: Float?, anchor: LatLng) {
        val accuracy = accuracyM ?: return
        if (accuracy > rules.signals.parkedPositionMaxAccuracyM) return
        if (GeoMath.distanceMeters(anchor, location) > rules.parking.positionMaxDriftM + accuracy) return
        val clamped = max(accuracy, rules.signals.parkedPositionBestClaimM).toDouble()
        val weight = 1.0 / (clamped * clamped)
        weightSum += weight
        latSum += location.latitude * weight
        lonSum += location.longitude * weight
        count++
        if (accuracy < bestAccuracy) bestAccuracy = accuracy
    }

    fun fix(fixedAtMs: Long): VehicleFix? {
        if (count == 0) return null
        return VehicleFix(
            location = LatLng(latSum / weightSum, lonSum / weightSum),
            accuracyM = max(bestAccuracy, rules.signals.parkedPositionBestClaimM),
            fixedAtMs = fixedAtMs,
            sampleCount = count
        )
    }
}
