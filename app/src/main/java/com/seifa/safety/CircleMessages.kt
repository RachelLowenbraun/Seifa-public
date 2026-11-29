package com.seifa.safety

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

/**
 * The text Safety Circle contacts receive.
 *
 * Written to be acted on, not just read: who it's about, that it's a
 * Seifa child-safety alert, when the vehicle stopped, where it was left
 * (with a map link and an honest accuracy), and exactly what to do.
 *
 * It never says a child *is* in the car. Seifa can't know that; it knows
 * the driver stopped and didn't confirm everyone got out.
 */
class CircleMessages(
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val locale: Locale = Locale.getDefault(),
    /** Write the messages in Hebrew (the app's language setting). */
    private val hebrew: Boolean = false
) {
    private val timeFormat = DateTimeFormatter.ofPattern("HH:mm", locale)

    fun alert(driver: DriverProfile, session: SafetySession): String {
        if (hebrew) return alertHebrew(driver, session)
        val name = driver.name.ifBlank { "A Seifa user" }
        val stoppedAt = time(session.stoppedAtMs)
        val minutes = session.circleAlertedAtMs?.let { ((it - session.stoppedAtMs) / 60_000.0).roundToInt() }
        return buildString {
            if (session.isTest) append("*** SEIFA TEST - NOT A REAL ALERT. No action needed. ***\n")
            append("SEIFA CHILD-SAFETY ALERT\n")
            append("$name stopped driving at $stoppedAt")
            if (minutes != null && minutes > 0) append(" ($minutes min ago)")
            append(" and has not confirmed that everyone got out of the car.\n")
            append("Seifa cannot see inside the car. Please check now.\n")
            if (driver.phone.isNotBlank()) append("1. Call $name now: ${driver.phone}\n")
            else append("1. Call $name now.\n")
            val vehicle = session.vehicle
            if (vehicle != null) {
                val lat = "%.6f".format(Locale.US, vehicle.location.latitude)
                val lon = "%.6f".format(Locale.US, vehicle.location.longitude)
                append("2. If there's no answer, go to the car: https://maps.google.com/?q=$lat,$lon")
                vehicle.accuracyM?.let { append(" (within about ${it.roundToInt()} m)") }
                append("\n")
            } else {
                append("2. If there's no answer, go to where they parked. Seifa has no location for the car.\n")
            }
            append("3. If you can't reach them or the car quickly, call emergency services.")
        }
    }

    /**
     * The SMS version of [alert]: who, when, a number to call, where the car
     * is — nothing else. Hebrew SMS is sent as UCS-2 (67 characters a part)
     * and Android allows an app 30 parts a minute, so the long alert (6 parts
     * in Hebrew) to four or five contacts could hit the limit and silently
     * fail for the last ones. This one fits in 2 parts in Hebrew and 1 in
     * English for a typical name. WhatsApp and push keep the full text.
     */
    fun smsAlert(driver: DriverProfile, session: SafetySession): String {
        val stoppedAt = time(session.stoppedAtMs)
        val car = session.vehicle?.let {
            "maps.google.com/?q=" + "%.5f".format(Locale.US, it.location.latitude) + "," +
                "%.5f".format(Locale.US, it.location.longitude)
        }
        return if (hebrew) {
            val name = driver.name.ifBlank { "נהג/ת" }
            buildString {
                if (session.isTest) append("בדיקה בלבד! ")
                append("SEIFA: $name עצר/ה ב-$stoppedAt ולא אישר/ה שכולם יצאו מהרכב.")
                if (driver.phone.isNotBlank()) append(" התקשרו ${driver.phone}.")
                append(if (car != null) " הרכב: $car" else " מיקום הרכב לא ידוע.")
            }
        } else {
            val name = driver.name.ifBlank { "A Seifa driver" }
            buildString {
                if (session.isTest) append("TEST ONLY! ")
                append("SEIFA ALERT: $name stopped at $stoppedAt and hasn't confirmed everyone is out of the car.")
                if (driver.phone.isNotBlank()) append(" Call ${driver.phone}.")
                append(if (car != null) " Car: $car" else " Car location unknown.")
            }
        }
    }

    /**
     * The circle was alerted and the car is now moving again, but the
     * driver still hasn't confirmed. Deliberately not an all-clear: the
     * car moving says nothing about who is inside it.
     */
    fun drivingAgain(driver: DriverProfile, atMs: Long, test: Boolean = false): String {
        val at = time(atMs)
        return if (hebrew) {
            val name = driver.name.ifBlank { "הנהג/ת" }
            (if (test) "בדיקת SEIFA - " else "") +
                "עדכון SEIFA: הרכב של $name חזר לנסוע בשעה $at, אבל $name עדיין לא אישר/ה שכולם בסדר. המשיכו לנסות להשיג אותם."
        } else {
            val name = driver.name.ifBlank { "The driver" }
            (if (test) "SEIFA TEST - " else "") +
                "SEIFA UPDATE: $name's car started moving again at $at, but $name still hasn't confirmed everyone is OK. Please keep trying to reach them."
        }
    }

    fun allClear(driver: DriverProfile, resolution: Resolution, atMs: Long, test: Boolean = false): String =
        (if (test) (if (hebrew) "בדיקת SEIFA - " else "SEIFA TEST - ") else "") + allClearText(driver, resolution, atMs)

    private fun allClearText(driver: DriverProfile, resolution: Resolution, atMs: Long): String {
        if (hebrew) return allClearHebrew(driver, resolution, atMs)
        val name = driver.name.ifBlank { "The driver" }
        val at = time(atMs)
        return when (resolution) {
            Resolution.DRIVING_RESUMED ->
                "SEIFA UPDATE: $name's car started moving again at $at — they're back with the car. No further action needed."
            Resolution.MONITORING_STOPPED ->
                "SEIFA UPDATE: $name turned Seifa off at $at without confirming. Please make sure you've reached them."
            else ->
                "SEIFA UPDATE: $name confirmed at $at that everyone is out of the car. No further action needed. Thank you."
        }
    }

    private fun alertHebrew(driver: DriverProfile, session: SafetySession): String {
        val name = driver.name.ifBlank { "משתמש/ת Seifa" }
        val stoppedAt = time(session.stoppedAtMs)
        val minutes = session.circleAlertedAtMs?.let { ((it - session.stoppedAtMs) / 60_000.0).roundToInt() }
        return buildString {
            if (session.isTest) append("*** בדיקה של SEIFA - לא התראה אמיתית. אין צורך לפעול. ***\n")
            append("התראת בטיחות ילדים - SEIFA\n")
            append("$name הפסיק/ה לנסוע בשעה $stoppedAt")
            if (minutes != null && minutes > 0) append(" (לפני $minutes דקות)")
            append(" ולא אישר/ה שכולם יצאו מהרכב.\n")
            append("Seifa לא יכולה לראות מה יש בתוך הרכב. אנא בדקו עכשיו.\n")
            if (driver.phone.isNotBlank()) append("1. התקשרו עכשיו אל $name: ${driver.phone}\n")
            else append("1. התקשרו עכשיו אל $name.\n")
            val vehicle = session.vehicle
            if (vehicle != null) {
                val lat = "%.6f".format(Locale.US, vehicle.location.latitude)
                val lon = "%.6f".format(Locale.US, vehicle.location.longitude)
                append("2. אם אין מענה, גשו לרכב: https://maps.google.com/?q=$lat,$lon")
                vehicle.accuracyM?.let { append(" (ברדיוס של כ-${it.roundToInt()} מ׳)") }
                append("\n")
            } else {
                append("2. אם אין מענה, גשו למקום שבו חנו. ל-Seifa אין מיקום של הרכב.\n")
            }
            append("3. אם אינכם מצליחים להשיג אותם או להגיע לרכב במהירות, התקשרו לשירותי החירום.")
        }
    }

    private fun allClearHebrew(driver: DriverProfile, resolution: Resolution, atMs: Long): String {
        val name = driver.name.ifBlank { "הנהג/ת" }
        val at = time(atMs)
        return when (resolution) {
            Resolution.DRIVING_RESUMED ->
                "עדכון SEIFA: הרכב של $name חזר לנסוע בשעה $at — הם חזרו לרכב. אין צורך בפעולה נוספת."
            Resolution.MONITORING_STOPPED ->
                "עדכון SEIFA: $name כיבה/תה את Seifa בשעה $at בלי לאשר. אנא ודאו שהשגתם אותם."
            else ->
                "עדכון SEIFA: $name אישר/ה בשעה $at שהילד בטוח ושכולם יצאו מהרכב. אין צורך בפעולה נוספת. תודה."
        }
    }

    /**
     * Sent to a person when they're added to the Safety Circle, so an alert
     * never comes out of the blue. Links to the Seifa app ([appLink]): the
     * app alert rings on their phone, and a text is only the backup. While
     * Seifa is in closed testing ([inTesting]) their Gmail must be added to
     * the test before the link works.
     */
    fun invite(driver: DriverProfile, contactName: String, appLink: String, inTesting: Boolean): String {
        val first = contactName.trim().substringBefore(' ')
        return if (hebrew) {
            val name = driver.name.ifBlank { "משתמש/ת Seifa" }
            buildString {
                append(if (first.isNotBlank()) "שלום $first, " else "שלום, ")
                append("$name הוסיף/ה אותך למעגל הביטחון שלו/ה ב-Seifa.\n")
                append("אם $name יעצור/תעצור את הרכב ולא יאשר/תאשר שכולם יצאו, Seifa תשלח לך התראה עם מיקום הרכב.\n")
                append("התקינו את Seifa כדי לקבל התראה מצלצלת בטלפון: $appLink\n")
                if (inTesting) append("Seifa עדיין בבדיקה, ולכן צריך להוסיף קודם את כתובת ה-Gmail שלך: שלחו אותה ל$name.\n")
                append("אם האפליקציה לא תצליח להגיע אליך, תקבל/י SMS במקום.")
            }
        } else {
            val name = driver.name.ifBlank { "A Seifa user" }
            buildString {
                append(if (first.isNotBlank()) "Hi $first, " else "Hi, ")
                append("$name added you to their Seifa Safety Circle.\n")
                append("If $name stops the car and doesn't confirm everyone got out, Seifa will alert you with the car's location.\n")
                append("Install Seifa to get a ringing alert on your phone: $appLink\n")
                if (inTesting) append("Seifa is still being tested, so your Gmail address has to be added first: send it to $name.\n")
                append("If the app can't reach you, you'll get a text message instead.")
            }
        }
    }

    private fun time(ms: Long): String = timeFormat.format(Instant.ofEpochMilli(ms).atZone(zone))
}
