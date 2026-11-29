package com.seifa.safety

import com.seifa.journey.StopSignal
import com.seifa.journey.VehicleFix
import com.seifa.location.LatLng
import org.junit.Test
import java.time.ZoneOffset
import java.util.Locale
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CircleMessagesTest {

    private val messages = CircleMessages(ZoneOffset.UTC, Locale.US)
    private val driver = DriverProfile("Joshua", "+972501234567")
    private val session = SafetySession(
        stoppedAtMs = 8 * 3_600_000L,           // 08:00 UTC
        confirmedStopAtMs = 8 * 3_600_000L + 8_000L,
        stopSignal = StopSignal.STATIONARY,
        vehicle = VehicleFix(LatLng(32.0853, 34.781768), 6.4f, 0L, 30),
        solo = false,
        stage = SafetyStage.CIRCLE_ALERTED,
        stageEndsAtMs = null,
        circleAlertedAtMs = 8 * 3_600_000L + 600_000L
    )

    @Test
    fun `alert is actionable - who, when, where, and what to do`() {
        val text = messages.alert(driver, session)
        assertTrue(text.startsWith("SEIFA CHILD-SAFETY ALERT"))
        assertTrue("Joshua stopped driving at 08:00 (10 min ago)" in text)
        assertTrue("+972501234567" in text)
        assertTrue("https://maps.google.com/?q=32.085300,34.781768" in text)
        assertTrue("within about 6 m" in text)
        assertTrue("emergency services" in text)
    }

    @Test
    fun `alert never claims a child is in the car`() {
        val text = messages.alert(driver, session).lowercase()
        assertFalse("child is in" in text)
        assertFalse("child left" in text)
        assertFalse("child is out" in text)
        assertTrue("cannot see inside the car" in text)
    }

    @Test
    fun `alert without a vehicle position still tells contacts what to do`() {
        val text = messages.alert(driver, session.copy(vehicle = null))
        assertTrue("no location for the car" in text)
        assertFalse("maps.google.com" in text)
    }

    @Test
    fun `all-clear wording matches how it was resolved`() {
        assertTrue("confirmed at 08:15" in messages.allClear(driver, Resolution.CONFIRMED_AFTER_CIRCLE, 8 * 3_600_000L + 900_000L))
        assertTrue("started moving again" in messages.allClear(driver, Resolution.DRIVING_RESUMED, 0L))
        assertTrue("without confirming" in messages.allClear(driver, Resolution.MONITORING_STOPPED, 0L))
    }

    @Test
    fun `driving again is never worded as an all-clear`() {
        val en = messages.drivingAgain(driver, 0L)
        assertTrue("moving again" in en)
        assertTrue("hasn't confirmed" in en)
        assertTrue("No further action" !in en)
        val he = CircleMessages(hebrew = true).drivingAgain(driver, 0L)
        assertTrue("לא אישר" in he)
    }

    @Test
    fun `hebrew messages carry the same facts`() {
        val he = CircleMessages(ZoneOffset.UTC, Locale.US, hebrew = true)
        val text = he.alert(driver, session.copy(circleAlertedAtMs = session.stoppedAtMs + 9 * 60_000L))
        assertTrue(text.startsWith("התראת בטיחות ילדים - SEIFA"))
        assertTrue("08:00" in text)
        assertTrue("+972501234567" in text)
        assertTrue("maps.google.com/?q=" in text)
        assertTrue("לפני 9 דקות" in text)
        val clear = he.allClear(driver, Resolution.CONFIRMED_AFTER_CIRCLE, session.stoppedAtMs + 600_000L, test = true)
        assertTrue(clear.startsWith("בדיקת SEIFA - עדכון SEIFA"))
    }

    @Test
    fun `invitation names the driver and links to the app, in both languages`() {
        val link = com.seifa.rules.SeifaRules.DEFAULT.circle.inviteAppLink
        val en = messages.invite(driver, "Dana Levi", link, inTesting = true)
        assertTrue(en.startsWith("Hi Dana,"))
        assertTrue("Joshua added you" in en && link in en && "Gmail" in en)
        assertTrue("WhatsApp" !in en && "YES" !in en, "no WhatsApp promise, no reply-YES: $en")
        val he = CircleMessages(ZoneOffset.UTC, Locale.US, hebrew = true).invite(driver, "דנה", link, inTesting = true)
        assertTrue(he.startsWith("שלום דנה,") && link in he && "Gmail" in he)
        assertTrue("WhatsApp" !in he && "השיבו" !in he, "no WhatsApp promise, no reply-YES: $he")
        // After the public launch: no testing sentence.
        val launched = messages.invite(driver, "Dana Levi", "https://play.google.com/store/apps/details?id=com.seifa", inTesting = false)
        assertTrue("Gmail" !in launched && "id=com.seifa" in launched)
    }

    // ==================== SMS length (Android allows 30 parts a minute) ====================

    @Test
    fun `hebrew SMS alert fits in two UCS-2 parts`() {
        val he = CircleMessages(ZoneOffset.UTC, Locale.US, hebrew = true)
        val text = he.smsAlert(DriverProfile("רחל לוונבראון", "+972501234567"), session)
        assertTrue(text.length <= 134, "Hebrew SMS is ${text.length} chars: $text")
        assertTrue("+972501234567" in text)
        assertTrue("maps.google.com/?q=32.08530,34.78177" in text)
    }

    @Test
    fun `english SMS alert fits in one part`() {
        val text = messages.smsAlert(driver, session)
        assertTrue(text.length <= 160, "English SMS is ${text.length} chars: $text")
        assertTrue("Joshua stopped at 08:00" in text)
        assertTrue("+972501234567" in text)
    }

    @Test
    fun `SMS alert without a car location still says who and how to reach them`() {
        val text = messages.smsAlert(driver, session.copy(vehicle = null))
        assertTrue("Call +972501234567" in text)
        assertTrue("Car location unknown" in text)
    }
}

