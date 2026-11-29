package com.seifa.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Sign in with Google or email + password, then a texted code (decided 23 Nov 2026). */
class SignInStageTest {

    private val phone = "+972501234567"
    private val googleReady = AccountFacts(
        signedIn = true, providers = setOf(SignInStages.GOOGLE), emailVerified = true,
        mfaPhone = phone, circlePhone = phone
    )

    @Test
    fun `nobody signed in sees the sign-in screen and has no circle number`() {
        val f = AccountFacts(signedIn = false)
        assertEquals(SignInStage.SIGNED_OUT, SignInStages.stage(f))
        assertNull(SignInStages.circlePhone(f))
    }

    @Test
    fun `the old phone-only sign-in is turned off - asked to move over, no circle meanwhile (decided 23 Nov 2026)`() {
        val f = AccountFacts(signedIn = true, providers = setOf(SignInStages.PHONE), legacyPhone = phone)
        assertEquals(SignInStage.MOVE_OVER, SignInStages.stage(f))
        assertNull(SignInStages.circlePhone(f))
        // Even if it once had the circle number confirmed.
        assertNull(SignInStages.circlePhone(f.copy(circlePhone = phone, mfaPhone = phone)))
    }

    @Test
    fun `email and password needs the email confirmed, then a phone`() {
        val email = AccountFacts(signedIn = true, providers = setOf(SignInStages.PASSWORD))
        assertEquals(SignInStage.VERIFY_EMAIL, SignInStages.stage(email))
        assertNull(SignInStages.circlePhone(email))
        assertEquals(SignInStage.ADD_PHONE, SignInStages.stage(email.copy(emailVerified = true)))
    }

    @Test
    fun `Google needs no email link, only the phone`() {
        val g = googleReady.copy(mfaPhone = null, circlePhone = null)
        assertEquals(SignInStage.ADD_PHONE, SignInStages.stage(g))
        // Even if Google didn't mark the email as confirmed.
        assertEquals(SignInStage.ADD_PHONE, SignInStages.stage(g.copy(emailVerified = false)))
    }

    @Test
    fun `the circle can use the number only once the server confirmed it`() {
        val waiting = googleReady.copy(circlePhone = null)
        assertEquals(SignInStage.FINISHING, SignInStages.stage(waiting))
        assertNull(SignInStages.circlePhone(waiting))
        // A changed phone isn't used until the server confirms the new one.
        val changed = googleReady.copy(mfaPhone = "+972509999999")
        assertEquals(SignInStage.FINISHING, SignInStages.stage(changed))
        assertNull(SignInStages.circlePhone(changed))
        assertEquals(SignInStage.READY, SignInStages.stage(googleReady))
        assertEquals(phone, SignInStages.circlePhone(googleReady))
    }

    @Test
    fun `a moved-over account no longer counts as old`() {
        val moved = googleReady.copy(providers = setOf(SignInStages.GOOGLE, SignInStages.PHONE), legacyPhone = phone)
        assertEquals(SignInStage.READY, SignInStages.stage(moved))
    }

    @Test
    fun `email and password checks`() {
        assertTrue(SignInStages.looksLikeEmail(" dana@example.com "))
        assertFalse(SignInStages.looksLikeEmail("dana@example"))
        assertFalse(SignInStages.looksLikeEmail("dana example.com"))
        assertEquals(PasswordProblem.TOO_SHORT, SignInStages.passwordProblem("1234567"))
        assertNull(SignInStages.passwordProblem("12345678"))
    }

    @Test
    fun `a sign-in restored by Android's backup is forgotten, an update keeps it`() {
        // Reinstall or new phone: fresh install, signed in, but this install never signed in.
        assertTrue(SignInStages.forgetRestoredSignIn(markerExists = false, freshInstall = true, signedIn = true))
        // Updating the app keeps the sign-in (also the first update to 0.3.1).
        assertFalse(SignInStages.forgetRestoredSignIn(markerExists = false, freshInstall = false, signedIn = true))
        // Signed in on this install.
        assertFalse(SignInStages.forgetRestoredSignIn(markerExists = true, freshInstall = true, signedIn = true))
        assertFalse(SignInStages.forgetRestoredSignIn(markerExists = false, freshInstall = true, signedIn = false))
    }

    @Test
    fun `while texts can't be sent, skipping the phone opens Seifa without a circle number (23 Nov 2026)`() {
        val noPhone = googleReady.copy(mfaPhone = null, circlePhone = null)
        assertEquals(SignInStage.ADD_PHONE, SignInStages.stage(noPhone))
        assertFalse(SignInStages.mayUseApp(SignInStage.ADD_PHONE, phoneSkipped = false))
        assertTrue(SignInStages.mayUseApp(SignInStage.ADD_PHONE, phoneSkipped = true))
        assertNull(SignInStages.circlePhone(noPhone))
        // Skipping never skips the first step or the email link.
        assertFalse(SignInStages.mayUseApp(SignInStage.SIGNED_OUT, phoneSkipped = true))
        assertFalse(SignInStages.mayUseApp(SignInStage.VERIFY_EMAIL, phoneSkipped = true))
        assertFalse(SignInStages.mayUseApp(SignInStage.MOVE_OVER, phoneSkipped = true))
        // Once texts work (rule off), everyone who skipped is asked again.
        val strict = com.seifa.rules.SeifaRules.DEFAULT.let { it.copy(account = it.account.copy(allowSkipPhoneStep = false)) }
        assertFalse(SignInStages.mayUseApp(SignInStage.ADD_PHONE, phoneSkipped = true, rules = strict))
        assertTrue(SignInStages.mayUseApp(SignInStage.READY, phoneSkipped = false, rules = strict))
    }
}
