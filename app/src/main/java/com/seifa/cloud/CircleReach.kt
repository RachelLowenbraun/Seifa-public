package com.seifa.cloud

/** How a Safety Circle alert reached one member (Google Play builds, read live from the cloud). */
enum class ContactReach {
    /** Their Seifa app showed the alert. */
    SEEN_IN_APP,
    /** The server texted them, and the text went out. */
    TEXTED,
    /** Neither, so far. */
    NOT_YET,
}

/**
 * Who an alert really reached, so the driver isn't told "notified" for
 * someone nobody reached (decided 23 Nov 2026). In Google Play builds the
 * alert goes to the cloud: members' apps mark `received`, and the server
 * records whom it texted (`smsTo`) and how many texts went out.
 */
object CircleReach {

    /**
     * [contactPhone] as saved in the driver's circle (local or +country form).
     * [received]: phones whose app showed the alert, without "+".
     * [smsTo]: numbers the server texted; [textsSent] / [textsFailed] its result.
     * A partly failed batch counts nobody as texted, since it doesn't say who failed.
     */
    fun of(
        contactPhone: String,
        received: Set<String>,
        smsTo: List<String>,
        textsSent: Int?,
        textsFailed: Int?
    ): ContactReach {
        if (received.any { samePhone(contactPhone, it) }) return ContactReach.SEEN_IN_APP
        val allTextsWent = textsSent != null && textsSent > 0 && (textsFailed ?: 0) == 0
        if (allTextsWent && smsTo.any { samePhone(contactPhone, it) }) return ContactReach.TEXTED
        return ContactReach.NOT_YET
    }

    /**
     * "050-123 4567" and "+972501234567" are the same phone: compare the
     * last 9 digits (enough to tell a circle of 4 apart, in any country).
     */
    fun samePhone(a: String, b: String): Boolean {
        val x = a.filter { it.isDigit() }
        val y = b.filter { it.isDigit() }
        if (x.isEmpty() || y.isEmpty()) return false
        return x.takeLast(9) == y.takeLast(9)
    }
}
