package com.seifa

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.seifa.safety.ConfirmSource
import com.seifa.safety.DriverProfile
import com.seifa.safety.SafetyContact
import com.seifa.safety.SafetyCoordinator
import com.seifa.safety.SafetyUiState
import com.seifa.safety.data.DriverProfileStore
import com.seifa.safety.data.SafetyContactsRepository
import android.annotation.SuppressLint
import android.content.Context
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import com.seifa.journey.VehicleFix
import com.seifa.location.LatLng
import com.seifa.safety.data.CarLocationStore
import com.seifa.safety.data.SavedCarLocation
import com.seifa.safety.notify.WhatsAppCircleGateway
import com.seifa.safety.notify.WhatsAppSettings
import com.seifa.safety.notify.WhatsAppSettingsStore
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Home screen: live status, manual Activate / Solo Drive / confirm, and the
 * driver's details and Safety Circle. There is no on/off: Seifa runs at
 * all times (see MonitoringStarter).
 */
@HiltViewModel
class MainViewModel @Inject constructor(
    private val coordinator: SafetyCoordinator,
    private val contactsRepository: SafetyContactsRepository,
    private val profileStore: DriverProfileStore,
    private val carLocations: CarLocationStore,
    private val whatsAppSettings: WhatsAppSettingsStore,
    private val whatsApp: WhatsAppCircleGateway,
    @ApplicationContext private val appContext: Context,
    private val floatingButton: com.seifa.safety.ui.FloatingButtonController,
    private val sms: com.seifa.safety.notify.SmsSafetyCircleGateway,
    private val approvals: com.seifa.safety.data.ContactApprovalStore,
    safetyDao: com.seifa.safety.data.SafetyDao,
    driveEngine: com.seifa.motion.DriveDetectionEngine,
    private val account: com.seifa.cloud.CloudAccount,
    circleAlerts: com.seifa.cloud.CircleAlertWatcher
) : ViewModel() {

    /** Drivers whose Safety Circle this person is in, and their recent alerts. */
    val memberOf: StateFlow<List<com.seifa.cloud.CircleMembership>> = circleAlerts.memberOf
    val memberAlerts: StateFlow<List<com.seifa.cloud.MemberAlert>> = circleAlerts.alerts

    // ---- Seifa account: Google or email + password, then a code texted to the phone

    /** The number the Safety Circle knows this person by, or null until fully signed in. */
    val accountPhone: StateFlow<String?> = account.phone
    val signInStage: StateFlow<com.seifa.cloud.SignInStage> = account.stage
    val accountFacts: StateFlow<com.seifa.cloud.AccountFacts> = account.facts
    /** Finishing a sign-in: the (partly hidden) phone the code goes to. */
    val signInChallengePhone: StateFlow<String?> = account.challengePhone
    val signInFinishFailed: StateFlow<Boolean> = account.finishFailed
    val accountEmail: String? get() = account.email
    /** The name on the Google account, to fill in "Your name". */
    val accountName: String? get() = account.displayName
    val signInStep: StateFlow<com.seifa.cloud.SignInStep> = account.step
    val awaitingCode: Boolean get() = account.awaitingCode
    val signInSkipped: Boolean get() = account.skippedThisRun
    val phoneSkipped: StateFlow<Boolean> = account.phoneSkipped
    fun skipPhoneStep() = account.skipPhoneStep()

    fun attachSignIn(activity: android.app.Activity) = account.attach(activity)
    fun signInWithEmail(email: String, password: String) = account.signInWithEmail(email, password)
    fun createAccount(email: String, password: String) = account.createAccount(email, password)
    fun signInWithGoogle(activity: android.app.Activity) {
        viewModelScope.launch { account.signInWithGoogle(activity) }
    }
    fun sendPasswordReset(email: String) = account.sendPasswordReset(email)
    fun sendConfirmationEmail() = account.sendConfirmationEmail()
    fun checkEmailConfirmed(quiet: Boolean = false) = account.checkEmailConfirmed(quiet)
    fun sendFinishSignInCode(activity: android.app.Activity) = account.sendSignInCode(activity)
    fun cancelSignIn() = account.cancelSignIn()
    fun retryFinishSignIn() = account.finishNow()
    fun signOut() = account.signOut()

    /** "050-123 4567" with Israel → "+972501234567". */
    private val _deleting = MutableStateFlow(false)
    val deleting: StateFlow<Boolean> = _deleting.asStateFlow()

    /** Settings → Delete account. */
    fun deleteAccount(onDone: () -> Unit) {
        if (_deleting.value) return
        _deleting.value = true
        viewModelScope.launch {
            val ok = account.deleteAccount()
            _deleting.value = false
            show(if (ok) R.string.delete_done else R.string.delete_failed)
            if (ok) onDone()
        }
    }

    fun internationalNumber(phone: String, country: com.seifa.cloud.Country): String? =
        com.seifa.cloud.Countries.international(phone, country)

    /** Adds the phone as the second sign-in step. Returns false when the number doesn't look like a phone number. */
    fun sendSignInCode(activity: android.app.Activity, phone: String, country: com.seifa.cloud.Country): Boolean {
        val e164 = internationalNumber(phone, country) ?: return false
        account.sendCode(activity, e164)
        return true
    }

    fun resendSignInCode(activity: android.app.Activity) = account.resend(activity)
    fun confirmSignInCode(code: String) = account.confirmCode(code)
    fun changeSignInNumber() = account.reset()
    fun skipSignIn() = account.skipForNow()

    /** True while GPS and motion sensors are paused to save battery. */
    val lowPower: StateFlow<Boolean> = driveEngine.lowPower
    /** What the sensors say right now (Developer & testing). */
    val liveStatus: StateFlow<com.seifa.motion.LiveStatus?> = driveEngine.liveStatus

    /** Past safety checks, newest first (History tab). */
    val history: StateFlow<List<com.seifa.safety.data.SafetySessionEntity>> =
        safetyDao.observeRecentSessions(50).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Contacts that haven't replied YES to their invitation yet. */
    val pendingContacts: StateFlow<Set<Long>> = approvals.pending

    /** The driver saw their YES reply: mark the contact as confirmed. */
    fun confirmContact(id: Long) {
        approvals.approve(id)
    }

    fun resendInvite(contact: SafetyContact) {
        invite(contact.id, contact.name, contact.phone)
    }

    /** An invitation the driver is about to send from their own WhatsApp. */
    private val _pendingInvite = MutableStateFlow<PendingInvite?>(null)
    val pendingInvite: StateFlow<PendingInvite?> = _pendingInvite.asStateFlow()

    /**
     * WhatsApp installed: offer to send the invitation from the driver's own
     * WhatsApp (the driver taps Send there). Otherwise: a text message, as before.
     */
    private fun invite(id: Long, name: String, phone: String) {
        if (WhatsAppInvite.isAvailable(appContext)) {
            _pendingInvite.value = PendingInvite(id, name, phone, sms.inviteText(name))
        } else {
            sendInviteBySms(name, phone)
        }
    }

    private fun sendInviteBySms(name: String, phone: String) {
        if (com.seifa.BuildConfig.SERVER_SMS) {
            // Google Play build: no texting permission. Open the phone's own
            // messages app with the invitation filled in; the driver taps Send.
            val opened = runCatching {
                appContext.startActivity(
                    android.content.Intent(android.content.Intent.ACTION_SENDTO, android.net.Uri.parse("smsto:" + android.net.Uri.encode(phone)))
                        .putExtra("sms_body", sms.inviteText(name))
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }.isSuccess
            if (!opened) show(R.string.invite_failed)
            return
        }
        viewModelScope.launch {
            val problem = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { sms.sendInvite(name, phone) }
            show(if (problem == null) R.string.invite_sent else R.string.invite_failed)
        }
    }

    /** "Open WhatsApp" in the invite prompt. */
    fun sendPendingInviteOnWhatsApp() {
        val p = _pendingInvite.value ?: return
        _pendingInvite.value = null
        if (!WhatsAppInvite.open(appContext, p.phone, p.text, whatsAppSettings.settings.value.countryCode)) {
            sendInviteBySms(p.name, p.phone)
        }
    }

    /** "Send by text instead" in the invite prompt. */
    fun sendPendingInviteBySms() {
        val p = _pendingInvite.value ?: return
        _pendingInvite.value = null
        sendInviteBySms(p.name, p.phone)
    }

    fun dismissPendingInvite() {
        _pendingInvite.value = null
    }

    val savedCar: StateFlow<SavedCarLocation?> = carLocations.last
    val whatsAppConfig: StateFlow<WhatsAppSettings> = whatsAppSettings.settings
    val whatsAppLast: StateFlow<String?> = whatsAppSettings.lastResult

    private val _whatsAppStatus = MutableStateFlow<String?>(null)
    val whatsAppStatus: StateFlow<String?> = _whatsAppStatus.asStateFlow()

    /**
     * "Test alerts": starts the alerts as if the car had just stopped and
     * the silent buffer had run out. The car's location is a fresh GPS fix.
     */
    fun startTestAlert() {
        viewModelScope.launch {
            val fix = currentFix()
            if (coordinator.startTestAlert(fix)) show(R.string.test_alert_started)
            else show(R.string.test_alert_refused)
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun currentFix(): VehicleFix? = runCatching {
        withTimeoutOrNull(8_000) {
            val client = LocationServices.getFusedLocationProviderClient(appContext)
            val loc = client.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, CancellationTokenSource().token).awaitOrNull()
                ?: client.lastLocation.awaitOrNull()
            loc?.let {
                VehicleFix(LatLng(it.latitude, it.longitude), if (it.hasAccuracy()) it.accuracy else null, System.currentTimeMillis(), 1)
            }
        }
    }.getOrNull()

    fun saveWhatsApp(settings: WhatsAppSettings) {
        whatsAppSettings.save(settings)
        _whatsAppStatus.value = null
        show(R.string.home_saved)
    }

    fun sendWhatsAppTest() {
        viewModelScope.launch {
            _whatsAppStatus.value = appContext.getString(R.string.wa_sending)
            _whatsAppStatus.value = whatsApp.sendTestMessage(System.currentTimeMillis()) ?: appContext.getString(R.string.wa_sent)
        }
    }

    val safety: StateFlow<SafetyUiState> = coordinator.uiState

    val contacts: StateFlow<List<SafetyContact>> =
        contactsRepository.contacts.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val profile: StateFlow<DriverProfile> = profileStore.profile

    private val _message = MutableStateFlow<Int?>(null)
    val message: StateFlow<Int?> = _message.asStateFlow()

    fun activateManually() {
        viewModelScope.launch {
            if (coordinator.activateManually()) show(R.string.floating_activated)
            floatingButton.restore()
        }
    }

    /** Called whenever the home screen comes to the front. */
    fun resync() {
        viewModelScope.launch { coordinator.resync() }
    }

    fun confirmAllClear() {
        viewModelScope.launch { coordinator.confirmAllClear(ConfirmSource.APP) }
    }

    fun setSolo(solo: Boolean) {
        viewModelScope.launch {
            coordinator.setSolo(solo)
            if (!solo) floatingButton.restore()
        }
    }

    fun setTestOverrides(overrides: com.seifa.rules.TestOverrides) {
        viewModelScope.launch { coordinator.setTestOverrides(overrides) }
    }

    fun setDemoTimings(enabled: Boolean) {
        viewModelScope.launch { coordinator.setDemoTimings(enabled) }
    }

    fun saveProfile(name: String, phone: String) {
        profileStore.save(DriverProfile(name, phone)) // saved automatically, no message
    }

    fun addContact(name: String, phone: String) {
        if (name.isBlank() || phone.isBlank()) return
        viewModelScope.launch {
            val id = contactsRepository.add(name, phone)
            if (id == null) {
                show(R.string.home_circle_full)
                return@launch
            }
            approvals.markPending(id) // shown as pending until they reply YES
            // Let them know they're in the circle: from the driver's own
            // WhatsApp when possible, otherwise by text message.
            invite(id, name, phone)
        }
    }

    fun removeContact(id: Long) {
        viewModelScope.launch {
            contactsRepository.remove(id)
            approvals.forget(id)
        }
    }

    fun messageShown() {
        _message.value = null
    }

    private fun show(@StringRes res: Int) {
        _message.value = res
    }
}

/** Waits for a Play services task without needing the coroutines-play-services library. */
private suspend fun <T> com.google.android.gms.tasks.Task<T>.awaitOrNull(): T? = suspendCancellableCoroutine { cont ->
    addOnCompleteListener { task -> cont.resume(if (task.isSuccessful) task.result else null) }
}
