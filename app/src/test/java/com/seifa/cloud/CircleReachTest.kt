package com.seifa.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The driver sees who an alert really reached (decided 23 Nov 2026). */
class CircleReachTest {

    private val grandma = "050-123 4567"

    @Test
    fun `a member whose app showed the alert is seen in the app`() {
        assertEquals(ContactReach.SEEN_IN_APP, CircleReach.of(grandma, setOf("972501234567"), emptyList(), null, null))
    }

    @Test
    fun `nobody is counted as reached just because the alert was saved online`() {
        assertEquals(ContactReach.NOT_YET, CircleReach.of(grandma, emptySet(), emptyList(), null, null))
        // Picked for a text, but no text went out (texts not set up yet).
        assertEquals(ContactReach.NOT_YET, CircleReach.of(grandma, emptySet(), listOf("+972501234567"), null, null))
    }

    @Test
    fun `texted only when the server's texts went out`() {
        assertEquals(ContactReach.TEXTED, CircleReach.of(grandma, emptySet(), listOf("+972501234567"), 1, 0))
        // A partly failed batch doesn't say who failed: nobody counts as texted.
        assertEquals(ContactReach.NOT_YET, CircleReach.of(grandma, emptySet(), listOf("+972501234567", "+972509999999"), 1, 1))
        // Texted someone else.
        assertEquals(ContactReach.NOT_YET, CircleReach.of(grandma, emptySet(), listOf("+972509999999"), 1, 0))
    }

    @Test
    fun `local and international forms of a number match, different numbers don't`() {
        assertTrue(CircleReach.samePhone("050-123 4567", "+972501234567"))
        assertTrue(CircleReach.samePhone("+1 (555) 010-0000", "15550100000"))
        assertFalse(CircleReach.samePhone("050-123 4567", "+972501234568"))
        assertFalse(CircleReach.samePhone("", "+972501234567"))
    }
}
