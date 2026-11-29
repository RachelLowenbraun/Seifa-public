package com.seifa.rules

/**
 * ============================================================================
 *  SEIFA RULES — the one place where Seifa's behaviour is decided.
 * ============================================================================
 *
 * Every number and every yes/no choice that changes what a driver or their
 * Safety Circle experiences lives in this file. The rest of the app only
 * reads from here. To tune Seifa, change a value below and rebuild.
 *
 * How Seifa thinks (see docs: "Seifa — Stabilization Plan"):
 *
 *   DRIVING ──still 8 s──▶ STOPPED ──walking, or 5 still minutes──▶ PARKED
 *      ▲                      │                                        │
 *      └──── car moves ───────┘        4:00 countdown ▶ driver alert ▶ Safety Circle
 *
 *   - STOPPED is undecided. Nothing is shown and the car moving again simply
 *     continues the drive. Traffic lights and jams live here.
 *   - PARKED is confirmed. Only here do the countdown, the distance alert and
 *     the alerts exist.
 *
 * Units are the ones people use: km/h, metres, seconds, minutes.
 *
 * The Developer & testing screen can override a few of these on one phone
 * without rebuilding (see [withTestOverrides]). Two limits live on the
 * server and cannot be read from here; they are listed in [CircleRules].
 *
 * NOT in this file, on purpose: signal-processing constants (sensor sample
 * rates, filter settings). Those are engineering, not behaviour.
 */
data class SeifaRules(
    val tripStart: TripStartRules = TripStartRules(),
    val stopped: StoppedRules = StoppedRules(),
    val parking: ParkingRules = ParkingRules(),
    val countdown: CountdownRules = CountdownRules(),
    val driverAlert: DriverAlertRules = DriverAlertRules(),
    val circle: CircleRules = CircleRules(),
    val solo: SoloRules = SoloRules(),
    val account: AccountRules = AccountRules(),
    val button: ButtonRules = ButtonRules(),
    val warnings: WarningRules = WarningRules(),
    val batterySaving: BatterySavingRules = BatterySavingRules(),
    val signals: SignalRules = SignalRules()
) {
    /** Length of one alert stage; null for stages that don't end on a timer. */
    fun stageSeconds(stage: AlertStep): Int = when (stage) {
        AlertStep.COUNTDOWN -> countdown.minutes * 60
        AlertStep.GENTLE -> driverAlert.gentleSeconds
        AlertStep.URGENT -> driverAlert.urgentSeconds
        AlertStep.FINAL -> driverAlert.finalSeconds
    }

    /** Minutes from parking being confirmed until the Safety Circle is alerted. */
    val minutesFromParkedToCircle: Float
        get() = countdown.minutes + driverAlert.totalSeconds / 60f

    companion object {
        /** The rules as shipped. */
        val DEFAULT = SeifaRules()

        /** Short timings for a walk-through demo on a real phone. */
        fun demo() = SeifaRules(
            parking = ParkingRules(stillMinutes = 1f),
            countdown = CountdownRules(minutes = 1, visibleMinutes = 1, distanceAlertM = 60f, yellowFromSecondsLeft = 45, redFromSecondsLeft = 30),
            driverAlert = DriverAlertRules(gentleSeconds = 15, urgentSeconds = 30, finalSeconds = 15)
        )
    }
}

/** The timed steps of a safety check, in order. */
enum class AlertStep { COUNTDOWN, GENTLE, URGENT, FINAL }

// ============================================================================
//  1. TRIP START — when does Seifa decide "this is a drive"?
//     Principle: always two independent signs of a vehicle.
// ============================================================================
data class TripStartRules(
    // ---- Normal driving: nobody walks this fast, so speed alone is enough.
    /** Raise: fewer false starts on e-scooters; slower to catch town driving. */
    val fastSpeedKmh: Float = 20f,
    /** How long that speed must hold. Lower: faster start, more GPS-glitch risk. */
    val fastHoldSeconds: Int = 8,
    /** Just after Seifa starts (phone switched on mid-drive) a shorter hold is enough. */
    val fastHoldAfterSwitchOnSeconds: Int = 5,
    /** "Just after Seifa starts" means within this many seconds. */
    val switchOnWindowSeconds: Int = 120,

    // ---- Slow driving: speed AND (almost no steps, or Google says "in vehicle").
    /** Slowest speed that can start a trip this way. Lower: catches slower traffic, risks brisk walkers if steps are missing. */
    val slowMinSpeedKmh: Float = 7f,
    val slowHoldSeconds: Int = 20,
    /** Ground that must be covered in that time, so GPS jitter can't fake it. */
    val slowMinDistanceM: Float = 60f,
    /** More steps than this in the window means a person, not a car. */
    val slowMaxSteps: Int = 5,

    // ---- Crawl (under the slow speed): distance AND Google says "in vehicle".
    val crawlDistanceM: Float = 80f,
    val crawlWindowMinutes: Int = 5,
    /** If the phone counts steps, more than this cancels the crawl. */
    val crawlMaxSteps: Int = 25,
    /** true: "no steps" alone is never enough to start a trip in a crawl. */
    val crawlNeedsGoogleInVehicle: Boolean = true,

    // ---- Seifa's own motion engine (sensors + GPS) says "driving".
    val engineVerdictStartsTrip: Boolean = true,

    // ---- Manual "Activate".
    /** After Activate, the car counts as moving once it is this far with few steps. */
    val manualArmDistanceM: Float = 40f,
    /** Activate with no movement is dropped after this long. */
    val manualExpiryMinutes: Int = 10
)

// ============================================================================
//  2. STOPPED — the car stood still. Undecided: nothing is shown.
// ============================================================================
data class StoppedRules(
    /** Below this speed the car counts as standing. */
    val standstillSpeedKmh: Float = 5.4f,
    /** Standing this long makes the trip STOPPED (still invisible). */
    val standstillSeconds: Int = 8,

    // ---- Back to DRIVING, silently. Every rule also needs "no walking".
    /** This speed, held, continues the drive. */
    val resumeSpeedKmh: Float = 10f,
    /** If the phone can't count steps and Google doesn't say "in vehicle", require this higher speed. */
    val resumeSpeedWithoutStepInfoKmh: Float = 20f,
    val resumeHoldSeconds: Int = 3,
    /** Or: the car crept this far from where it stopped... */
    val resumeDistanceM: Float = 30f,
    /** ...with no more steps than this in the last [ParkingRules.walkingStepsWindowSeconds]. */
    val resumeMaxSteps: Int = 5
)

// ============================================================================
//  3. PARKING — what confirms the car is really parked?
// ============================================================================
data class ParkingRules(
    // ---- By walking.
    /** This many steps confirm parking. Lower: faster, more false parks from handling the phone. */
    val walkingMinSteps: Int = 10,
    /**
     * They must come within this many seconds: real walking is about two
     * steps a second. A few stray "steps" from bumps in a long traffic jam
     * are spread out and no longer add up to walking.
     */
    val walkingStepsWindowSeconds: Int = 20,
    /** Or Google "on foot" at this confidence (0-100)... */
    val walkingGoogleConfidence: Int = 75,
    /** ...held this long. */
    val walkingGoogleHoldSeconds: Int = 10,
    /** A "started walking" report from Android counts if it is no older than the stop minus this. */
    val walkingReportSlackSeconds: Int = 5,
    /** A "started walking" report older than this says nothing about now. */
    val walkingReportFreshSeconds: Int = 60,

    // ---- By time, when no walking is seen (phone left in the car).
    /**
     * DECIDED 16 Nov 2026: 5. Lower: earlier alert; more countdowns in long jams.
     * "Still" means not having moved [StoppedRules.resumeDistanceM] from where
     * the car stopped: moving that far always decides it sooner (drive or walk).
     */
    val stillMinutes: Float = 5f,

    // ---- In a garage.
    /** GPS gone this long while Google doesn't say "in vehicle" confirms parking. */
    val gpsLostSeconds: Int = 20,

    // ---- Driving off from PARKED.
    val driveOffSpeedKmh: Float = 20f,
    val driveOffHoldSeconds: Int = 3,
    /** Or the car crept this far from the parked spot... */
    val driveOffDistanceM: Float = 40f,
    /** ...with no more steps than this since the driver was last at the car. */
    val driveOffMaxSteps: Int = 5,
    /**
     * Same car or another one? If the driver walked away and the new drive
     * begins at least this far from the parked car, it is a different
     * vehicle and the check for the parked car stays open.
     */
    val otherVehicleDistanceM: Float = 100f,
    /** DECIDED 16 Nov 2026: true. Same car driving off closes the check; the next stop gets a new one. */
    val sameCarDriveOffClosesCheck: Boolean = true,
    /** Within this distance the phone counts as "at the car". */
    val atCarRadiusM: Float = 10f,

    // ---- Where exactly the car is parked (for the map sent to the circle).
    val positionAveragingSeconds: Int = 60,
    val positionMaxDriftM: Float = 15f
)

// ============================================================================
//  4. COUNTDOWN — shown on the floating button from the moment of PARKED.
// ============================================================================
data class CountdownRules(
    /** DECIDED 22 Nov 2026: 4 (was 5). Minutes from PARKED to the first driver alert. */
    val minutes: Int = 4,
    /**
     * DECIDED 22 Nov 2026: 3 (was 2). The driver sees only the last this-many
     * minutes of the countdown; before that the check runs silently
     * (nothing on the float, the notification or the home screen). With a
     * 4-minute countdown: 1 silent minute, then 3:00 counting down.
     * Set equal to [minutes] to show the countdown from the start.
     */
    val visibleMinutes: Int = 3,
    /**
     * DECIDED 22 Nov 2026: false (as in 0.2.2). Walking-confirmed parking
     * also shows only the last [visibleMinutes], like any other parking.
     * true: when walking confirmed the parking, the whole countdown is
     * shown from the start (tried in 0.2.4 and 0.2.5, then taken back).
     */
    val showWholeWhenWalking: Boolean = false,
    /**
     * DECIDED 22 Nov 2026: true. One quiet Bell A when the countdown appears
     * on the floating button (after the silent minute), at the alerts'
     * starting volume. Not for Deactivated trips.
     */
    val chimeWhenShown: Boolean = true,
    /**
     * DECIDED 17 Nov 2026. Colour of the countdown on the floating button:
     * blue, then yellow from this many seconds left...
     */
    val yellowFromSecondsLeft: Int = 90,
    /** ...and red from this many seconds left (the final minute). */
    val redFromSecondsLeft: Int = 60,
    /** Walking this far from the car ends the countdown early. DECIDED: 150. */
    val distanceAlertM: Float = 150f,
    /** true: distance only counts while the driver is walking (a car pulling away can't trigger it). */
    val distanceAlertNeedsWalking: Boolean = true,
    /** "Walking" for the distance alert means more steps than this since leaving the car. */
    val distanceWalkingMinSteps: Int = 15,
    /** Readings in a row that must agree, so one GPS jump can't trigger. */
    val distanceConfirmReadings: Int = 3,
    /** Phone positions less accurate than this are ignored for the distance alert. */
    val distanceMaxAccuracyM: Float = 50f
)

// ============================================================================
//  5. DRIVER ALERT — on the driver's phone, before anyone else is told.
//     DECIDED 22 Nov 2026: 3.5 minutes in total, getting stronger:
//     1.5 min Bell A on the blue screen, 1 min ring on the blue screen,
//     1 min red screen, then the Safety Circle.
// ============================================================================
data class DriverAlertRules(
    /**
     * Step 1: blue full-screen alert with the soft bell pair (Bell A),
     * repeating closer and closer together while the volume rises.
     */
    val gentleSeconds: Int = 90,
    /** Step 1: the first gap between bells... */
    val gentleBellFirstGapSeconds: Int = 12,
    /** ...shrinking steadily to this by the end of step 1. Bell A itself lasts about 3 s. */
    val gentleBellLastGapSeconds: Int = 4,
    /** Step 2: the same blue screen, now the usual ring every [urgentRingEverySeconds]. */
    val urgentSeconds: Int = 60,
    /** Step 3: red screen, ringing every [finalRingEverySeconds]. Then the Safety Circle. */
    val finalSeconds: Int = 60,
    val urgentRingEverySeconds: Int = 10,
    val finalRingEverySeconds: Int = 5,
    /** Volume the alarm starts at (0-1) and how long it takes to reach full (the length of step 1). */
    val volumeStart: Float = 0.25f,
    val volumeRampSeconds: Int = 90,
    /** true: while the full-screen alert is in front, the floating countdown is put away (one countdown, not two). */
    val hideFloatDuringFullScreenAlert: Boolean = true,
    /** DECIDED 22 Nov 2026: GENTLE. From which step the alert takes over the whole screen. */
    val fullScreenFrom: AlertStep = AlertStep.GENTLE,
    /** Up to which step one tap on the notification is enough to confirm. After it: press and hold. */
    val oneTapConfirmUntil: AlertStep = AlertStep.GENTLE,
    val holdToConfirmSeconds: Int = 3,
    /** A step reached late (after a restart) is still shown at least this long. */
    val minStepVisibleSeconds: Int = 10,
    /** Seifa keeps the phone's processor awake during a check, at most this long. */
    val keepAwakeMinutes: Int = 45
) {
    val totalSeconds: Int get() = gentleSeconds + urgentSeconds + finalSeconds
}

// ============================================================================
//  6. SAFETY CIRCLE
// ============================================================================
data class CircleRules(
    val maxContacts: Int = 4,
    /** A circle member's app shows an alert for this long. */
    val alertVisibleToMembersHours: Int = 6,
    /** true: if the circle was alerted and the car then drives off, they are told "moving again, not confirmed" — never "all clear". */
    val tellCircleWhenCarMovesUnconfirmed: Boolean = true,
    /**
     * DECIDED 23 Nov 2026: the invitation links to Seifa on Google Play.
     * During the closed test that is the testers' join page, and the
     * invitation says the member's Gmail must be added first; after the
     * public launch, set [inviteSaysAppInTesting] false and use the store link
     * (https://play.google.com/store/apps/details?id=com.seifa).
     */
    val inviteAppLink: String = "https://play.google.com/apps/testing/com.seifa",
    val inviteSaysAppInTesting: Boolean = true,
    /**
     * FOR REFERENCE ONLY — enforced on the server (functions/index.js:
     * BACKUP_TEXT_WAIT_SECONDS). DECIDED 23 Nov 2026: the app alert comes
     * first; a member is texted only if their phone hasn't shown the alert
     * within this many seconds (or they don't have the app). Follow-up
     * texts (all clear, moving again) go only to members who were texted.
     */
    val serverBackupTextWaitSeconds: Int = 30,
    /**
     * FOR REFERENCE ONLY — these two are enforced on the server
     * (functions/index.js: MAX_RECIPIENTS, MAX_TEXTS_PER_DAY). Changing
     * them here does nothing; change them there and deploy.
     */
    val serverMaxRecipientsPerAlert: Int = 4,
    val serverMaxTextsPerDriverPerDay: Int = 60,
    /**
     * false until Twilio is paid for and circleAlertSms is deployed with the
     * real keys (23 Nov 2026: not yet). While false, the Google Play
     * version's alert screen tells the driver that only members with the
     * Seifa app are alerted. Set true once texts go out.
     */
    val serverTextsSetUp: Boolean = false
)

// ============================================================================
//  7. SOLO DRIVE — "no child with me on this trip".
// ============================================================================
data class SoloRules(
    /** After a Solo trip, "Did you pick up a child on the way?" can be answered for this long. */
    val afterTripQuestionMinutes: Int = 30,
    /**
     * DECIDED 23 Nov 2026: true. The question after a Deactivated trip comes
     * with one quiet Bell A and a short buzz, so an unexpected pickup isn't
     * missed (it was a silent notification up to 0.2.8).
     */
    val afterTripQuestionChime: Boolean = true,
    /** true: every new trip starts protected; Solo never carries over. */
    val resetsEveryTrip: Boolean = true,
    /**
     * DECIDED 22 Nov 2026: true. A deactivated trip closes as soon as
     * parking is confirmed by the regular rules (walking away, 5 still
     * minutes, lost GPS or Close): there is no child to check, so there is
     * no extra wait. false: it first waits [CountdownRules.minutes]
     * silently, as up to 0.2.5.
     */
    val closesAtParking: Boolean = true
)

// ============================================================================
//  7a. SIGNING IN — the Seifa account
// ============================================================================
/**
 * DECIDED 23 Nov 2026: everyone (drivers and Safety Circle members) signs in
 * with Google, or an email and password, and then a code texted to their
 * phone (two-step sign-in), every time they sign in. That phone is the
 * number their Safety Circle knows them by. Testers signed in the old way
 * (phone only) are asked to sign in the new way and keep their circle.
 * The two steps are enforced by Firebase (Authentication → SMS multi-factor).
 *
 * DECIDED 23 Nov 2026: signing in (both steps) comes first, right after
 * choosing the language: before choosing driver or Safety Circle member and
 * before any permission is asked. There is no "Skip for now".
 *
 * DECIDED 23 Nov 2026: the old phone-only sign-in is turned off completely.
 * An old sign-in no longer reaches the Safety Circle (the app and the
 * database rules both refuse it) until the person signs in the new way.
 */
data class AccountRules(
    /** Shortest password for an email account (Firebase's own minimum is 6). */
    val minPasswordLength: Int = 8,
    /** While waiting for the email link to be opened, check this often. */
    val emailLinkCheckSeconds: Int = 5,
    /**
     * true: a sign-in that Android's backup brings back (reinstall, new
     * phone) is dropped, so the person signs in again with the texted code.
     */
    val signInAgainAfterReinstall: Boolean = true,
    /**
     * TEMPORARY, DECIDED 23 Nov 2026: real texts can't be sent yet (Firebase
     * fails with an internal error), so people may skip "Add your phone" and
     * use Seifa signed in with Google or email only. Their Safety Circle stays
     * off until they add the phone (Settings → Your account). Set false once
     * texts work: everyone who skipped is then asked for the phone again.
     */
    val allowSkipPhoneStep: Boolean = true
)

// ============================================================================
//  7b. FLOATING BUTTON — what pressing and holding it does
// ============================================================================
data class ButtonRules(
    /**
     * DECIDED 17 Nov 2026: true. Holding the button while the car is
     * STOPPED (parking not confirmed) opens two choices instead of acting:
     * "Deactivate" (no child on this trip) or "Close" (arrived, everyone
     * is out). false: the hold deactivates straight away, as before.
     * While driving the hold always deactivates; once PARKED it confirms.
     */
    val stoppedHoldOffersChoice: Boolean = true,
    /** The two choices close by themselves after this long if nothing is tapped. */
    val choiceAutoCloseSeconds: Int = 8
)

// ============================================================================
//  8. WARNINGS about Seifa itself
// ============================================================================
data class WarningRules(
    /** Below this charge, and not charging, warn once a day. */
    val lowBatteryPercent: Int = 15,
    val batteryCheckMinutes: Int = 5,
    /** "Seifa was off during a drive" is shown only if the drive was this recent. */
    val restartWarningWindowHours: Int = 6
)

// ============================================================================
//  9. BATTERY SAVING (only when the driver switched it on)
// ============================================================================
data class BatterySavingRules(
    /** Sensors wake up at this speed... */
    val wakeSpeedKmh: Float = 20f,
    /** ...or after moving this far. */
    val wakeDistanceM: Float = 800f,
    /** While asleep, look at the location this often. */
    val idleLocationSeconds: Int = 60,
    /** Sensors stay fully on this long after a drive, */
    val keepFullAfterDriveMinutes: Int = 10,
    /** this long after being woken, */
    val wakeHoldMinutes: Int = 3,
    /** and this long after Seifa starts. */
    val startupFullMinutes: Int = 2
)

// ============================================================================
//  10. SIGNAL QUALITY — when is a reading good enough to act on?
// ============================================================================
data class SignalRules(
    /** Google's "on foot" counts from this confidence (0-100). */
    val onFootConfidence: Int = 60,
    /** Google's "in vehicle" counts from this confidence. */
    val inVehicleConfidence: Int = 50,
    /** GPS readings at least this accurate can prove the phone moved. */
    val goodGpsAccuracyM: Float = 20f,
    /** GPS readings worse than this are ignored altogether. */
    val maxGpsAccuracyM: Float = 50f,
    /**
     * The step total is trusted only if the phone confirmed it within this
     * many seconds. Older than that, steps are UNKNOWN — never "zero".
     */
    val stepsFreshSeconds: Int = 8,
    /** Parked-position readings worse than this are left out of the average. */
    val parkedPositionMaxAccuracyM: Float = 30f,
    /** Never claim the parked position is more accurate than this. */
    val parkedPositionBestClaimM: Float = 3f,
    /** Seifa's motion engine: speed that scores as "certainly driving", and the score needed. */
    val engineFullSpeedKmh: Float = 36f,
    val engineDrivingScore: Float = 0.65f
)

// ============================================================================
//  TEST OVERRIDES — what Developer & testing can change on one phone.
// ============================================================================
/** Null = use the rule as written above. */
data class TestOverrides(
    /** Countdown length. */
    val bufferMs: Long? = null,
    val walkAwayDistanceM: Float? = null,
    val gentleMs: Long? = null,
    val urgentMs: Long? = null,
    val finalMs: Long? = null,
    /** Still time that confirms parking. */
    val stillMs: Long? = null
) {
    val any: Boolean
        get() = bufferMs != null || walkAwayDistanceM != null || gentleMs != null ||
            urgentMs != null || finalMs != null || stillMs != null
}

fun SeifaRules.withTestOverrides(o: TestOverrides): SeifaRules = copy(
    parking = parking.copy(stillMinutes = o.stillMs?.let { it / 60_000f } ?: parking.stillMinutes),
    countdown = countdown.copy(
        minutes = o.bufferMs?.let { (it / 60_000L).toInt().coerceAtLeast(1) } ?: countdown.minutes,
        distanceAlertM = o.walkAwayDistanceM ?: countdown.distanceAlertM
    ),
    driverAlert = driverAlert.copy(
        gentleSeconds = o.gentleMs?.let { (it / 1000L).toInt() } ?: driverAlert.gentleSeconds,
        urgentSeconds = o.urgentMs?.let { (it / 1000L).toInt() } ?: driverAlert.urgentSeconds,
        finalSeconds = o.finalMs?.let { (it / 1000L).toInt() } ?: driverAlert.finalSeconds
    )
)

// ---- unit helpers used by the code that reads the rules ----
internal val Float.kmh: Float get() = this / 3.6f
internal val Int.secondsMs: Long get() = this * 1000L
internal val Int.minutesMs: Long get() = this * 60_000L
internal val Float.minutesMs: Long get() = (this * 60_000f).toLong()
internal val Int.hoursMs: Long get() = this * 3_600_000L
