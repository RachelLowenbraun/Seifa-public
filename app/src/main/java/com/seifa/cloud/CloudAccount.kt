package com.seifa.cloud

import android.app.Activity
import android.content.Context
import android.util.Log
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.firebase.FirebaseException
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.FirebaseTooManyRequestsException
import com.google.firebase.auth.AuthResult
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.auth.FirebaseAuthInvalidCredentialsException
import com.google.firebase.auth.FirebaseAuthInvalidUserException
import com.google.firebase.auth.FirebaseAuthMultiFactorException
import com.google.firebase.auth.FirebaseAuthRecentLoginRequiredException
import com.google.firebase.auth.FirebaseAuthUserCollisionException
import com.google.firebase.auth.FirebaseAuthWeakPasswordException
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GetTokenResult
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.auth.MultiFactorResolver
import com.google.firebase.auth.PhoneAuthCredential
import com.google.firebase.auth.PhoneAuthOptions
import com.google.firebase.auth.PhoneAuthProvider
import com.google.firebase.auth.PhoneMultiFactorGenerator
import com.google.firebase.auth.PhoneMultiFactorInfo
import com.google.firebase.functions.FirebaseFunctions
import com.seifa.R
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "CloudAccount"

/** Must match the server functions' region (Tel Aviv). */
private const val REGION = "me-west1"

/** The custom claim the server sets once the phone is confirmed (functions/index.js, confirmPhone). */
private const val CLAIM_PHONE = "seifa_phone"

/**
 * Firebase's test numbers (Authentication → Sign-in method → SMS
 * multi-factor → Phone numbers for testing): no text is sent, the code is
 * fixed there. Only these, and only in test copies installed from a file
 * (debug builds), skip Google's app check: such copies can't pass it, so
 * Android would open a browser check instead. The Google Play version never
 * skips it (it passes silently). Keep in step with the Firebase list.
 * +1 650-555-0123 is also the Google Play reviewers' phone.
 */
private val FIREBASE_TEST_NUMBERS = setOf("+16505550123")

/** [phone] is a Firebase test number. A partly hidden one (+*******0123) is matched on its length and last digits. */
internal fun isFirebaseTestNumber(phone: String?): Boolean {
    if (phone.isNullOrBlank()) return false
    if (phone in FIREBASE_TEST_NUMBERS) return true
    if ('*' !in phone) return false
    val shown = phone.takeLastWhile { it != '*' }.filter { it.isDigit() }
    return shown.length >= 4 && FIREBASE_TEST_NUMBERS.any { it.length == phone.length && it.endsWith(shown) }
}

/** Where the current sign-in action is up to. */
sealed interface SignInStep {
    data object Idle : SignInStep
    /** Signing in, creating the account, or talking to Google. */
    data object Working : SignInStep
    data object Sending : SignInStep
    /** A code was texted to [phone]; waiting for the person to type it (or for Android to read it). */
    data class CodeSent(val phone: String, val sentAtMs: Long) : SignInStep
    data object Verifying : SignInStep
    /** An email went out: the confirmation link, or the link to reset the password. */
    data class EmailSent(val email: String, val reset: Boolean) : SignInStep
    data class Failed(val reason: SignInProblem, val detail: String? = null) : SignInStep
}

enum class SignInProblem {
    BAD_NUMBER, BAD_CODE, TOO_MANY_TRIES, NO_INTERNET, OTHER,
    BAD_EMAIL, WRONG_PASSWORD, EMAIL_IN_USE, WEAK_PASSWORD,
    NO_GOOGLE_ACCOUNT, EMAIL_NOT_CONFIRMED, SIGN_IN_AGAIN, SERVER,
}

/**
 * The person's Seifa account. Signing in has two steps: Google, or an
 * email and password; then a code texted to their phone, every time they
 * sign in. That phone is the number their Safety Circle knows them by.
 * See [SignInStages] for the order of the steps.
 */
@Singleton
class CloudAccount @Inject constructor(@ApplicationContext private val context: Context) {

    private val auth: FirebaseAuth? = runCatching { FirebaseAuth.getInstance() }
        .onFailure { Log.e(TAG, "Firebase isn't available", it) }
        .getOrNull()
    private val functions: FirebaseFunctions? = runCatching { FirebaseFunctions.getInstance(REGION) }.getOrNull()

    private val prefs = context.getSharedPreferences("seifa_account", Context.MODE_PRIVATE)

    private val _facts = MutableStateFlow(AccountFacts(signedIn = false))
    val facts: StateFlow<AccountFacts> = _facts.asStateFlow()

    private val _stage = MutableStateFlow(SignInStage.SIGNED_OUT)
    /** How far the sign-in is. */
    val stage: StateFlow<SignInStage> = _stage.asStateFlow()

    private val _phone = MutableStateFlow<String?>(null)
    /** The number the Safety Circle knows this person by (+972…), or null until fully signed in. */
    val phone: StateFlow<String?> = _phone.asStateFlow()

    val uid: String? get() = auth?.currentUser?.uid
    val email: String? get() = auth?.currentUser?.email
    val displayName: String? get() = auth?.currentUser?.displayName?.takeIf { it.isNotBlank() }

    private val _step = MutableStateFlow<SignInStep>(SignInStep.Idle)
    val step: StateFlow<SignInStep> = _step.asStateFlow()

    /** Signing in to an account that has a phone: waiting for the texted code. */
    private var resolver: MultiFactorResolver? = null
    private val _challengePhone = MutableStateFlow<String?>(null)
    /** The phone the code goes to while finishing a sign-in (partly hidden, e.g. +*******4567). */
    val challengePhone: StateFlow<String?> = _challengePhone.asStateFlow()

    private var verificationId: String? = null
    private var resendToken: PhoneAuthProvider.ForceResendingToken? = null
    private var lastPhone: String? = null
    private var lastActivity: java.lang.ref.WeakReference<Activity>? = null
    /** The code being typed adds a phone (true) or finishes a sign-in (false). */
    private var addingPhone = true

    /** A code was sent and hasn't been used yet: show the code box (also after a wrong code). */
    val awaitingCode: Boolean get() = verificationId != null

    /** True if the person chose "Skip for now" after a failed attempt (asked again on the next app start). */
    var skippedThisRun: Boolean = false
        private set

    private val _phoneSkipped = MutableStateFlow(false)
    /** This account chose "Skip for now" on "Add your phone" (allowed while texts don't work). */
    val phoneSkipped: StateFlow<Boolean> = _phoneSkipped.asStateFlow()

    fun skipPhoneStep() {
        val uid = auth?.currentUser?.uid ?: return
        prefs.edit().putBoolean("phone_skipped_$uid", true).apply()
        verificationId = null
        _step.value = SignInStep.Idle
        _phoneSkipped.value = true
    }

    fun skipForNow() {
        skippedThisRun = true
        prefs.edit().putLong("skipped_at", System.currentTimeMillis()).apply()
        _step.value = SignInStep.Idle
    }

    // ------------------------------------------------------------ step 1

    fun signInWithEmail(email: String, password: String) {
        val a = auth ?: return noFirebase()
        if (!SignInStages.looksLikeEmail(email)) { _step.value = SignInStep.Failed(SignInProblem.BAD_EMAIL); return }
        _step.value = SignInStep.Working
        a.signInWithEmailAndPassword(email.trim(), password).addOnCompleteListener(::afterFirstStep)
    }

    fun createAccount(email: String, password: String) {
        val a = auth ?: return noFirebase()
        if (!SignInStages.looksLikeEmail(email)) { _step.value = SignInStep.Failed(SignInProblem.BAD_EMAIL); return }
        if (SignInStages.passwordProblem(password) != null) { _step.value = SignInStep.Failed(SignInProblem.WEAK_PASSWORD); return }
        _step.value = SignInStep.Working
        a.createUserWithEmailAndPassword(email.trim(), password).addOnCompleteListener { task ->
            if (!task.isSuccessful) return@addOnCompleteListener fail(task.exception, sending = false)
            markSignedInHere()
            sendConfirmationEmail()
        }
    }

    /** Google's account chooser, then Firebase. */
    suspend fun signInWithGoogle(activity: Activity) {
        val a = auth ?: return noFirebase()
        _step.value = SignInStep.Working
        val idToken = try {
            val option = GetSignInWithGoogleOption.Builder(context.getString(R.string.google_web_client_id)).build()
            val request = GetCredentialRequest.Builder().addCredentialOption(option).build()
            val credential = CredentialManager.create(activity).getCredential(activity, request).credential
            if (credential is CustomCredential && credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                GoogleIdTokenCredential.createFrom(credential.data).idToken
            } else null
        } catch (e: GetCredentialCancellationException) {
            // The person closed the account chooser: nothing to say. Anything
            // else (e.g. a key Google doesn't know yet) is shown, not hidden.
            val byPerson = e.message?.contains("cancelled by the user", ignoreCase = true) == true ||
                e.message?.contains("canceled by the user", ignoreCase = true) == true ||
                e.message?.contains("user cancel", ignoreCase = true) == true
            Log.w(TAG, "Google sign-in cancelled: ${e.message}")
            _step.value = if (byPerson) SignInStep.Idle else SignInStep.Failed(SignInProblem.OTHER, e.message ?: e.type)
            return
        } catch (e: NoCredentialException) {
            _step.value = SignInStep.Failed(SignInProblem.NO_GOOGLE_ACCOUNT)
            return
        } catch (e: GetCredentialException) {
            Log.w(TAG, "Google sign-in problem", e)
            _step.value = SignInStep.Failed(SignInProblem.OTHER, e.message)
            return
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.w(TAG, "Google sign-in problem", e)
            _step.value = SignInStep.Failed(SignInProblem.OTHER, e.message)
            return
        }
        if (idToken == null) { _step.value = SignInStep.Failed(SignInProblem.OTHER, "No Google account was returned"); return }
        a.signInWithCredential(GoogleAuthProvider.getCredential(idToken, null)).addOnCompleteListener(::afterFirstStep)
    }

    fun sendPasswordReset(email: String) {
        val a = auth ?: return noFirebase()
        if (!SignInStages.looksLikeEmail(email)) { _step.value = SignInStep.Failed(SignInProblem.BAD_EMAIL); return }
        _step.value = SignInStep.Working
        a.sendPasswordResetEmail(email.trim()).addOnCompleteListener { task ->
            // Sent or not, say the same thing: Firebase doesn't reveal which emails have an account.
            _step.value = if (task.isSuccessful || task.exception is FirebaseAuthInvalidUserException) {
                SignInStep.EmailSent(email.trim(), reset = true)
            } else problemOf(task.exception, sending = false)
        }
    }

    private fun afterFirstStep(task: Task<AuthResult>) {
        if (task.isSuccessful) {
            markSignedInHere()
            _step.value = SignInStep.Idle
            auth?.currentUser?.let { user -> trustGoogleEmail(user).addOnCompleteListener { refresh() } }
            refresh()
            return
        }
        val e = task.exception
        if (e is FirebaseAuthMultiFactorException) {
            // The account has a phone: text it a code to finish signing in.
            markSignedInHere()
            val r = e.resolver
            val hint = r.hints.filterIsInstance<PhoneMultiFactorInfo>().firstOrNull()
            if (hint == null) { _step.value = SignInStep.Failed(SignInProblem.OTHER, "No phone on this account"); return }
            resolver = r
            addingPhone = false
            verificationId = null
            _challengePhone.value = hint.phoneNumber
            _step.value = SignInStep.Idle
            lastActivity?.get()?.let { sendSignInCode(it) }
            return
        }
        fail(e, sending = false)
    }

    // ------------------------------------------------------------ email link

    fun sendConfirmationEmail() {
        val user = auth?.currentUser ?: return
        _step.value = SignInStep.Working
        user.sendEmailVerification().addOnCompleteListener { task ->
            _step.value = if (task.isSuccessful) SignInStep.EmailSent(user.email.orEmpty(), reset = false)
            else problemOf(task.exception, sending = false)
        }
    }

    /** "I've confirmed it", and every few seconds while the person is on that screen. */
    fun checkEmailConfirmed(quiet: Boolean = false) {
        val user = auth?.currentUser ?: return
        if (!quiet) _step.value = SignInStep.Working
        user.reload().addOnCompleteListener { task ->
            val confirmed = auth?.currentUser?.isEmailVerified == true
            if (confirmed) {
                // A fresh token carries the confirmed email, which adding a phone needs.
                auth?.currentUser?.getIdToken(true)
                _step.value = SignInStep.Idle
            } else if (!quiet) {
                _step.value = if (task.isSuccessful) SignInStep.Failed(SignInProblem.EMAIL_NOT_CONFIRMED)
                else problemOf(task.exception, sending = false)
            }
            refresh()
        }
    }

    // ------------------------------------------------------------ step 2: the texted code

    /** The person typed their number to add it as the second step. [e164] e.g. +972501234567. */
    fun sendCode(activity: Activity, e164: String, resend: Boolean = false) {
        val a = auth ?: return noFirebase()
        val user = a.currentUser ?: return
        lastActivity = java.lang.ref.WeakReference(activity)
        lastPhone = e164
        addingPhone = true
        _step.value = SignInStep.Sending
        skipAppCheckForTestNumber(activity, e164)
        trustGoogleEmail(user).continueWithTask { t ->
            if (t.isSuccessful) user.multiFactor.session
            else Tasks.forException(t.exception ?: RuntimeException("Couldn't confirm the Google email"))
        }.addOnCompleteListener { task ->
            if (!task.isSuccessful) return@addOnCompleteListener fail(task.exception, sending = true)
            val builder = PhoneAuthOptions.newBuilder(a)
                .setPhoneNumber(e164)
                .setMultiFactorSession(task.result)
                .setTimeout(60L, TimeUnit.SECONDS)
                .setActivity(activity)
                .requireSmsValidation(true)
                .setCallbacks(callbacks)
            val token = resendToken
            if (resend && token != null) builder.setForceResendingToken(token)
            runCatching { PhoneAuthProvider.verifyPhoneNumber(builder.build()) }.onFailure { fail(it, sending = true) }
        }
    }

    /**
     * Adding a phone needs a confirmed email. Google confirms its accounts'
     * emails, but Firebase doesn't always record that (seen 23 Nov 2026), so
     * the server (trustGoogleEmail) marks a Google account's email confirmed
     * and the token is refreshed. Done at once for anyone else.
     */
    private fun trustGoogleEmail(user: FirebaseUser): Task<Unit> {
        val isGoogle = user.providerData.any { it.providerId == SignInStages.GOOGLE }
        val f = functions
        if (!isGoogle || user.isEmailVerified || f == null) return Tasks.forResult(Unit)
        return f.getHttpsCallable("trustGoogleEmail").call()
            .continueWithTask { t ->
                if (t.isSuccessful) user.reload()
                else Tasks.forException<Void>(t.exception ?: RuntimeException("trustGoogleEmail failed"))
            }
            .continueWithTask { t ->
                if (t.isSuccessful) user.getIdToken(true)
                else Tasks.forException<GetTokenResult>(t.exception ?: RuntimeException("reload failed"))
            }
            .continueWith { t ->
                if (!t.isSuccessful) throw (t.exception ?: RuntimeException("token refresh failed"))
                Log.i(TAG, "Google email confirmed")
                Unit
            }
    }

    /** Finishing a sign-in: text the code to the account's phone. */
    fun sendSignInCode(activity: Activity, resend: Boolean = false) {
        val a = auth ?: return noFirebase()
        val r = resolver ?: return
        val hint = r.hints.filterIsInstance<PhoneMultiFactorInfo>().firstOrNull() ?: return
        lastActivity = java.lang.ref.WeakReference(activity)
        lastPhone = hint.phoneNumber
        addingPhone = false
        _step.value = SignInStep.Sending
        skipAppCheckForTestNumber(activity, hint.phoneNumber)
        val builder = PhoneAuthOptions.newBuilder(a)
            .setMultiFactorHint(hint)
            .setMultiFactorSession(r.session)
            .setTimeout(60L, TimeUnit.SECONDS)
            .setActivity(activity)
            .requireSmsValidation(true)
            .setCallbacks(callbacks)
        val token = resendToken
        if (resend && token != null) builder.setForceResendingToken(token)
        runCatching { PhoneAuthProvider.verifyPhoneNumber(builder.build()) }.onFailure { fail(it, sending = true) }
    }

    /** Remembers the screen so a sign-in that needs a code can text it straight away. */
    fun attach(activity: Activity) { lastActivity = java.lang.ref.WeakReference(activity) }

    fun resend(activity: Activity) {
        if (addingPhone) lastPhone?.let { sendCode(activity, it, resend = true) } else sendSignInCode(activity, resend = true)
    }

    /** The person typed the 6-digit code. */
    fun confirmCode(code: String) {
        val id = verificationId ?: run { _step.value = SignInStep.Failed(SignInProblem.BAD_CODE); return }
        val digits = code.filter { it.isDigit() }
        if (digits.length != 6) { _step.value = SignInStep.Failed(SignInProblem.BAD_CODE); return }
        secondStep(PhoneAuthProvider.getCredential(id, digits))
    }

    private fun secondStep(credential: PhoneAuthCredential) {
        val assertion = PhoneMultiFactorGenerator.getAssertion(credential)
        _step.value = SignInStep.Verifying
        if (addingPhone) {
            val user = auth?.currentUser ?: return
            user.multiFactor.enroll(assertion, "Phone").addOnCompleteListener { task ->
                if (!task.isSuccessful) return@addOnCompleteListener fail(task.exception, sending = false)
                Log.i(TAG, "Phone added as the second sign-in step")
                verificationId = null
                finishTriedFor = null
                _step.value = SignInStep.Idle
                auth?.currentUser?.reload()?.addOnCompleteListener { refresh() }
            }
        } else {
            val r = resolver ?: return
            r.resolveSignIn(assertion).addOnCompleteListener { task ->
                if (!task.isSuccessful) return@addOnCompleteListener fail(task.exception, sending = false)
                Log.i(TAG, "Signed in")
                resolver = null
                verificationId = null
                _challengePhone.value = null
                _step.value = SignInStep.Idle
                refresh()
            }
        }
    }

    /** Back to typing the number (or, while finishing a sign-in, back to the first step). */
    fun reset() {
        verificationId = null
        if (!addingPhone) cancelSignIn()
        _step.value = SignInStep.Idle
    }

    /** "Use a different account": leave the half-finished sign-in. */
    fun cancelSignIn() {
        resolver = null
        verificationId = null
        _challengePhone.value = null
        if (_stage.value != SignInStage.READY && _stage.value != SignInStage.MOVE_OVER) auth?.signOut()
        _step.value = SignInStep.Idle
        refresh()
    }

    private val callbacks = object : PhoneAuthProvider.OnVerificationStateChangedCallbacks() {
        // Android read the text itself.
        override fun onVerificationCompleted(credential: PhoneAuthCredential) = secondStep(credential)

        override fun onVerificationFailed(e: FirebaseException) = fail(e, sending = true)

        override fun onCodeSent(id: String, token: PhoneAuthProvider.ForceResendingToken) {
            verificationId = id
            resendToken = token
            _step.value = SignInStep.CodeSent(lastPhone.orEmpty(), System.currentTimeMillis())
        }
    }

    // ------------------------------------------------------------ the server confirms the number

    private var finishTriedFor: String? = null
    private val _finishFailed = MutableStateFlow(false)
    /** The server couldn't confirm the number (offline, or not set up yet): show "Try again". */
    val finishFailed: StateFlow<Boolean> = _finishFailed.asStateFlow()

    /** Asks the server to confirm the phone for the Safety Circle (and move over an old phone-only sign-in). */
    fun finishNow() {
        val f = functions ?: return
        val user = auth?.currentUser ?: return
        _finishFailed.value = false
        finishTriedFor = "${user.uid}:${_facts.value.mfaPhone}"
        f.getHttpsCallable("confirmPhone").call()
            .continueWithTask { t -> if (t.isSuccessful) user.getIdToken(true) else throw (t.exception ?: RuntimeException("confirmPhone failed")) }
            .addOnCompleteListener { t ->
                if (t.isSuccessful) {
                    val claim = t.result.claims[CLAIM_PHONE] as? String
                    Log.i(TAG, if (claim != null) "Phone confirmed for the Safety Circle" else "Server didn't confirm the phone")
                    if (claim != null) prefs.edit().putString("claim_${user.uid}", claim).apply() else _finishFailed.value = true
                    refresh()
                } else {
                    Log.w(TAG, "Couldn't confirm the phone with the server", t.exception)
                    _finishFailed.value = true
                }
            }
    }

    // ------------------------------------------------------------ state

    /** Reads the account again and works out the stage. */
    fun refresh() {
        val a = auth ?: return
        val user = a.currentUser
        if (user == null) { publish(AccountFacts(signedIn = false)); return }
        val providers = user.providerData.map { it.providerId }.toSet() - "firebase"
        val mfaPhone = runCatching {
            user.multiFactor.enrolledFactors.filterIsInstance<PhoneMultiFactorInfo>().firstOrNull()?.phoneNumber
        }.getOrNull()
        val base = AccountFacts(
            signedIn = true,
            providers = providers,
            emailVerified = user.isEmailVerified,
            mfaPhone = mfaPhone,
            legacyPhone = user.phoneNumber?.takeIf { SignInStages.PHONE in providers },
        )
        // What the server confirmed last time, so the app works offline straight away.
        val uid = user.uid
        publish(base.copy(circlePhone = prefs.getString("claim_$uid", null)))
        user.getIdToken(false).addOnSuccessListener { result ->
            if (a.currentUser?.uid != uid) return@addOnSuccessListener
            val claim = result.claims[CLAIM_PHONE] as? String
            if (claim != null) prefs.edit().putString("claim_$uid", claim).apply() else prefs.edit().remove("claim_$uid").apply()
            val facts = base.copy(circlePhone = claim)
            publish(facts)
            if (SignInStages.stage(facts) == SignInStage.FINISHING && finishTriedFor != "$uid:$mfaPhone") finishNow()
        }
    }

    private fun publish(facts: AccountFacts) {
        val uid = auth?.currentUser?.uid
        _phoneSkipped.value = uid != null && prefs.getBoolean("phone_skipped_$uid", false)
        _facts.value = facts
        _stage.value = SignInStages.stage(facts)
        _phone.value = SignInStages.circlePhone(facts)
    }

    /** Settings → Sign out. */
    fun signOut() {
        auth?.signOut()
        resolver = null
        verificationId = null
        _challengePhone.value = null
        _step.value = SignInStep.Idle
        refresh()
    }

    /**
     * Deletes this person's Seifa account: asks the server to erase
     * everything stored about them (profile, Safety Circle, alerts, their
     * place in other people's circles, the sign-in itself), then signs out
     * on this phone. Returns false if the request couldn't reach the
     * server (no connection) — nothing is deleted then.
     */
    suspend fun deleteAccount(): Boolean {
        val a = auth ?: return false
        val user = a.currentUser ?: return false
        val db = runCatching { com.google.firebase.firestore.FirebaseFirestore.getInstance() }.getOrNull() ?: return false
        val sent = kotlinx.coroutines.withTimeoutOrNull(20_000L) {
            kotlinx.coroutines.suspendCancellableCoroutine<Boolean> { cont ->
                db.collection("deletionRequests").document(user.uid)
                    .set(mapOf("phone" to (_phone.value ?: _facts.value.mfaPhone), "requestedAt" to com.google.firebase.firestore.FieldValue.serverTimestamp()))
                    .addOnCompleteListener { if (cont.isActive) cont.resumeWith(Result.success(it.isSuccessful)) }
            }
        } ?: false
        if (!sent) return false
        a.signOut()
        verificationId = null
        prefs.edit().clear().apply()
        _step.value = SignInStep.Idle
        refresh()
        return true
    }

    // ------------------------------------------------------------ helpers

    /** Android's backup can restore the sign-in on a reinstall or new phone: sign in again instead. */
    private fun forgetRestoredSignIn() {
        val a = auth ?: return
        val marker = File(context.noBackupFilesDir, "signed_in_here")
        val fresh = runCatching {
            @Suppress("DEPRECATION")
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            info.firstInstallTime == info.lastUpdateTime
        }.getOrDefault(false)
        if (SignInStages.forgetRestoredSignIn(marker.exists(), fresh, a.currentUser != null)) {
            Log.i(TAG, "Sign-in came back from a backup: asking to sign in again")
            a.signOut()
            prefs.edit().clear().apply()
        }
        if (!fresh) markSignedInHere()
    }

    /** Only for Firebase test numbers, only in a test copy (debug build). See [FIREBASE_TEST_NUMBERS]. */
    private fun skipAppCheckForTestNumber(activity: Activity, phone: String?) {
        val debuggable = (activity.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        runCatching { auth?.firebaseAuthSettings?.setAppVerificationDisabledForTesting(debuggable && isFirebaseTestNumber(phone)) }
    }

    private fun markSignedInHere() {
        runCatching { File(context.noBackupFilesDir, "signed_in_here").takeIf { !it.exists() }?.writeText("1") }
    }


    private fun noFirebase() { _step.value = SignInStep.Failed(SignInProblem.OTHER, "Firebase not set up") }

    private fun fail(e: Throwable?, sending: Boolean) {
        Log.w(TAG, "Sign-in problem", e)
        if (e is FirebaseAuthRecentLoginRequiredException) {
            // Adding a phone needs a recent sign-in: start again from the first step.
            resolver = null
            verificationId = null
            _challengePhone.value = null
            auth?.signOut()
            refresh()
        }
        _step.value = problemOf(e, sending)
    }

    private fun problemOf(e: Throwable?, sending: Boolean): SignInStep.Failed {
        val reason = when (e) {
            is FirebaseAuthWeakPasswordException -> SignInProblem.WEAK_PASSWORD
            is FirebaseAuthUserCollisionException -> SignInProblem.EMAIL_IN_USE
            is FirebaseAuthRecentLoginRequiredException -> SignInProblem.SIGN_IN_AGAIN
            is FirebaseAuthInvalidUserException -> SignInProblem.WRONG_PASSWORD
            is FirebaseAuthInvalidCredentialsException -> when {
                e.errorCode == "ERROR_INVALID_EMAIL" -> SignInProblem.BAD_EMAIL
                e.errorCode == "ERROR_INVALID_PHONE_NUMBER" -> SignInProblem.BAD_NUMBER
                e.errorCode == "ERROR_INVALID_VERIFICATION_CODE" -> SignInProblem.BAD_CODE
                sending -> SignInProblem.BAD_NUMBER
                // Wrong password, or no account with that email (Firebase doesn't say which).
                else -> SignInProblem.WRONG_PASSWORD
            }
            is com.google.firebase.functions.FirebaseFunctionsException -> SignInProblem.SERVER
            is FirebaseTooManyRequestsException -> SignInProblem.TOO_MANY_TRIES
            is FirebaseNetworkException -> SignInProblem.NO_INTERNET
            else -> if ((e as? FirebaseAuthException)?.errorCode == "ERROR_UNVERIFIED_EMAIL" ||
                e?.message?.contains("verified email", ignoreCase = true) == true) SignInProblem.EMAIL_NOT_CONFIRMED else SignInProblem.OTHER
        }
        return SignInStep.Failed(reason, e?.message)
    }

    // Last, so every property above is ready before the first refresh.
    init {
        forgetRestoredSignIn()
        refresh()
        auth?.addAuthStateListener { refresh() }
        auth?.addIdTokenListener(FirebaseAuth.IdTokenListener { refresh() })
    }
}
