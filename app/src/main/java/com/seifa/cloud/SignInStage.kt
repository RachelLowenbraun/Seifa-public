package com.seifa.cloud

import com.seifa.rules.SeifaRules

/**
 * What the signed-in Seifa account has so far (read from Firebase).
 *
 * Signing in has two steps (decided 23 Nov 2026):
 *  1. Google, or an email and password (the email confirmed by a link).
 *  2. A code texted to the person's phone, every time they sign in (MFA).
 *     That phone is also the number their Safety Circle knows them by.
 * The server then confirms that number for the Safety Circle
 * ([circlePhone], the `seifa_phone` claim) and moves over anything saved
 * under an old phone-only sign-in with the same number.
 */
data class AccountFacts(
    val signedIn: Boolean,
    /** Sign-in methods: [SignInStages.PASSWORD], [SignInStages.GOOGLE], [SignInStages.PHONE]. */
    val providers: Set<String> = emptySet(),
    val emailVerified: Boolean = false,
    /** The phone confirmed as the second sign-in step, if any. */
    val mfaPhone: String? = null,
    /** The number the server confirmed for the Safety Circle. */
    val circlePhone: String? = null,
    /** A phone-only sign-in from before 0.3.1. Turned off: it no longer reaches the Safety Circle. */
    val legacyPhone: String? = null,
)

enum class SignInStage {
    /** Show "Continue with Google" and email + password. */
    SIGNED_OUT,
    /** Signed in the old way (phone only, turned off): ask them to sign in the new way. */
    MOVE_OVER,
    /** Email and password account whose email isn't confirmed yet. */
    VERIFY_EMAIL,
    /** No phone yet for the second step. */
    ADD_PHONE,
    /** Phone added; waiting for the server to confirm it for the Safety Circle. */
    FINISHING,
    READY,
}

enum class PasswordProblem { TOO_SHORT }

object SignInStages {
    const val PASSWORD = "password"
    const val GOOGLE = "google.com"
    const val PHONE = "phone"

    /** Shortest password for an email account (SeifaRules → account). */
    val minPassword: Int get() = SeifaRules.DEFAULT.account.minPasswordLength

    fun stage(f: AccountFacts): SignInStage = when {
        !f.signedIn -> SignInStage.SIGNED_OUT
        PASSWORD !in f.providers && GOOGLE !in f.providers ->
            if (f.legacyPhone != null) SignInStage.MOVE_OVER else SignInStage.SIGNED_OUT
        GOOGLE !in f.providers && !f.emailVerified -> SignInStage.VERIFY_EMAIL
        f.mfaPhone == null -> SignInStage.ADD_PHONE
        f.circlePhone != f.mfaPhone -> SignInStage.FINISHING
        else -> SignInStage.READY
    }

    /**
     * The number the Safety Circle knows this person by, or null until both
     * sign-in steps are done (the database only lets them in with a number
     * the server confirmed). The old phone-only sign-in gets nothing.
     */
    fun circlePhone(f: AccountFacts): String? =
        if (stage(f) == SignInStage.READY) f.circlePhone else null

    /**
     * Seifa opens past the sign-in screen: fully signed in, or signed in
     * with the phone step skipped while that's allowed (SeifaRules → account).
     */
    fun mayUseApp(stage: SignInStage, phoneSkipped: Boolean, rules: SeifaRules = SeifaRules.DEFAULT): Boolean =
        stage == SignInStage.READY ||
            (stage == SignInStage.ADD_PHONE && phoneSkipped && rules.account.allowSkipPhoneStep)

    fun looksLikeEmail(email: String): Boolean = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$").matches(email.trim())

    fun passwordProblem(password: String): PasswordProblem? =
        if (password.length < minPassword) PasswordProblem.TOO_SHORT else null

    /**
     * Android's backup can bring back the app's saved sign-in on a reinstall
     * or a new phone. Seifa makes the person sign in again (with the texted
     * code) instead. [markerExists]: this install has signed-in before (a
     * file that is never backed up). [freshInstall]: installed, not updated.
     */
    fun forgetRestoredSignIn(
        markerExists: Boolean,
        freshInstall: Boolean,
        signedIn: Boolean,
        rules: SeifaRules = SeifaRules.DEFAULT
    ): Boolean = rules.account.signInAgainAfterReinstall && signedIn && !markerExists && freshInstall
}
