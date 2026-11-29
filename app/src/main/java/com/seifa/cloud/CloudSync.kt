package com.seifa.cloud

import android.content.Context
import android.util.Log
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import com.google.firebase.messaging.FirebaseMessaging
import com.seifa.AppLanguage
import com.seifa.BuildConfig
import com.seifa.safety.DriverProfile
import com.seifa.safety.Resolution
import com.seifa.safety.SafetyContact
import com.seifa.safety.SafetySession
import com.seifa.safety.data.DriverProfileStore
import com.seifa.safety.data.SafetyContactsRepository
import com.seifa.safety.notify.WhatsAppSettingsStore
import com.seifa.safety.notify.toE164
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "CloudSync"

/**
 * Keeps the person's Safety Circle in the cloud (Firestore) so circle
 * members can be reached by the Seifa app, not only by text message:
 *
 *  - users/{uid}: name, confirmed phone, language, push tokens.
 *  - circles/{uid}: the driver's circle. Members are listed by phone
 *    number; when a member signs in to Seifa with that number they are
 *    added to `memberUids` (they "joined").
 *  - alerts/{id}: one per Safety Circle alert, so members' apps can show
 *    it, and the server can send push notifications.
 *
 * Everything here is best effort and never blocks the safety check. In
 * pilot builds text messages from the phone and WhatsApp stay the primary
 * way the circle is alerted; in Google Play builds the alert document is
 * also what makes the server send the text messages.
 * Firestore keeps writes made offline and sends them when back online.
 */
@Singleton
class CloudSync @Inject constructor(
    @ApplicationContext private val context: Context,
    private val account: CloudAccount,
    private val profiles: DriverProfileStore,
    private val contacts: SafetyContactsRepository,
    private val whatsAppSettings: WhatsAppSettingsStore
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val db: FirebaseFirestore? = runCatching { FirebaseFirestore.getInstance() }
        .onFailure { Log.e(TAG, "Firestore isn't available", it) }
        .getOrNull()
    private var started = false

    private val countryCode: String get() = whatsAppSettings.settings.value.countryCode

    /** Called once when the app starts. */
    @OptIn(kotlinx.coroutines.FlowPreview::class)
    fun start() {
        if (started || db == null) return
        started = true
        scope.launch {
            combine(account.phone, profiles.profile, contacts.contacts) { phone, profile, list -> Triple(phone, profile, list) }
                .debounce(1_500)
                .distinctUntilChanged()
                .collect { (phone, profile, list) ->
                    if (phone != null) runCatching {
                        // After a reinstall the circle list on the phone is empty: bring it
                        // back from the cloud rather than wiping it there.
                        val uid = account.uid
                        if (uid != null && restoreCheckedFor != uid) {
                            if (list.isEmpty() && restoreFromCloud(uid)) return@runCatching
                            restoreCheckedFor = uid
                        }
                        push(phone, profile, list)
                    }.onFailure { Log.w(TAG, "Sync failed", it) }
                }
        }
    }

    /** The account whose cloud circle was already compared with the phone's list in this run. */
    private var restoreCheckedFor: String? = null

    /**
     * The phone's circle list is empty: if the cloud has members (Seifa was
     * reinstalled, or the person signed in on a new phone), add them back to
     * the phone. Returns true when members were restored; the list changing
     * then sends the next sync. Throws when the cloud can't be read, so
     * nothing is wiped while offline.
     */
    private suspend fun restoreFromCloud(uid: String): Boolean {
        val db = db ?: return false
        val doc = kotlinx.coroutines.suspendCancellableCoroutine<com.google.firebase.firestore.DocumentSnapshot> { cont ->
            db.collection("circles").document(uid).get()
                .addOnSuccessListener { if (cont.isActive) cont.resumeWith(Result.success(it)) }
                .addOnFailureListener { if (cont.isActive) cont.resumeWith(Result.failure(it)) }
        }
        restoreCheckedFor = uid
        val phones = (doc.get("memberPhones") as? List<*>).orEmpty().filterIsInstance<String>()
        if (phones.isEmpty()) return false
        val names = doc.get("members") as? Map<*, *>
        phones.forEach { p ->
            val name = ((names?.get(p) as? Map<*, *>)?.get("name") as? String).orEmpty()
            contacts.add(name.ifBlank { p }, p)
        }
        Log.i(TAG, "Restored ${phones.size} Safety Circle members from the cloud")
        return true
    }

    /** A new push-notification token for this phone (from [SeifaMessagingService]). */
    fun saveToken(token: String) {
        val uid = account.uid ?: return
        db?.collection("users")?.document(uid)
            ?.set(mapOf("fcmTokens" to FieldValue.arrayUnion(token)), SetOptions.merge())
            ?.addOnFailureListener { Log.w(TAG, "Couldn't save push token", it) }
    }

    private fun push(phone: String, profile: DriverProfile, list: List<SafetyContact>) {
        val db = db ?: return
        val uid = account.uid ?: return

        db.collection("users").document(uid).set(
            mapOf(
                "name" to profile.name.trim(),
                "phone" to phone,
                "language" to AppLanguage.current(context),
                "platform" to "android",
                "updatedAt" to FieldValue.serverTimestamp()
            ),
            SetOptions.merge()
        )
        FirebaseMessaging.getInstance().token.addOnSuccessListener { saveToken(it) }

        // The driver's own circle. Only these fields are replaced; members'
        // "joined" entries are kept.
        val members = list.mapNotNull { c -> toE164(c.phone, countryCode)?.let { it to c } }.toMap()
        db.collection("circles").document(uid).set(
            mapOf(
                "ownerUid" to uid,
                "ownerName" to profile.name.trim(),
                "ownerPhone" to phone,
                "memberPhones" to members.keys.toList(),
                "members" to members.mapValues { (_, c) -> mapOf("name" to c.name) },
                "updatedAt" to FieldValue.serverTimestamp()
            ),
            SetOptions.mergeFields("ownerUid", "ownerName", "ownerPhone", "memberPhones", "members", "updatedAt")
        ).addOnFailureListener { Log.w(TAG, "Couldn't save circle", it) }

        // Circles this person was added to: mark them as joined.
        db.collection("circles").whereArrayContains("memberPhones", phone).get()
            .addOnSuccessListener { snap ->
                snap.documents.filter { it.id != uid }.forEach { doc ->
                    doc.reference.update(
                        mapOf(
                            "memberUids" to FieldValue.arrayUnion(uid),
                            "joined.${phone.removePrefix("+")}" to mapOf("uid" to uid, "name" to profile.name.trim(), "at" to System.currentTimeMillis())
                        )
                    ).addOnFailureListener { Log.w(TAG, "Couldn't join circle ${doc.id}", it) }
                }
            }
            .addOnFailureListener { Log.w(TAG, "Couldn't look up circles", it) }
    }

    /**
     * The Safety Circle was alerted: record it so members' apps can be
     * notified — and, in Google Play builds, so the server texts them
     * (`serverSms`). Returns false if it couldn't be recorded at all
     * (not signed in, no Firestore). Writes made offline are sent as soon
     * as the phone has data again.
     */
    fun alertStarted(session: SafetySession, nowMs: Long): Boolean {
        val db = db ?: return false
        val uid = account.uid ?: return false
        val phone = account.phone.value ?: return false
        scope.launch {
            runCatching {
                val profile = profiles.current()
                val members = contacts.current().mapNotNull { toE164(it.phone, countryCode) }
                val fix = session.vehicle
                db.collection("alerts").document(alertId(uid, session)).set(
                    mapOf(
                        "ownerUid" to uid,
                        "ownerName" to profile.name.trim(),
                        "ownerPhone" to phone,
                        "memberPhones" to members,
                        "status" to "active",
                        "test" to session.isTest,
                        "stoppedAtMs" to session.stoppedAtMs,
                        "alertedAtMs" to nowMs,
                        "car" to fix?.let { mapOf("lat" to it.location.latitude, "lng" to it.location.longitude, "accuracyM" to it.accuracyM) },
                        "serverSms" to BuildConfig.SERVER_SMS,
                        "lang" to AppLanguage.current(context),
                        "timeZone" to java.util.TimeZone.getDefault().id,
                        "createdAt" to FieldValue.serverTimestamp()
                    )
                )
            }.onFailure { Log.w(TAG, "Couldn't record alert", it) }
        }
        return true
    }

    /**
     * The car is moving again but the driver hasn't confirmed. Circle
     * members are told (by the server in Google Play builds) — not an all-clear.
     */
    fun drivingAgain(session: SafetySession, nowMs: Long): Boolean {
        val db = db ?: return false
        val uid = account.uid ?: return false
        runCatching {
            db.collection("alerts").document(alertId(uid, session)).set(
                mapOf("drivingAgainAtMs" to nowMs),
                SetOptions.merge()
            )
        }.onFailure { Log.w(TAG, "Couldn't record driving again", it) }
        return true
    }

    /** The alert ended (driver confirmed, drove off...). */
    fun alertResolved(session: SafetySession, resolution: Resolution, nowMs: Long): Boolean {
        val db = db ?: return false
        val uid = account.uid ?: return false
        runCatching {
            db.collection("alerts").document(alertId(uid, session)).set(
                mapOf("status" to "resolved", "resolution" to resolution.name, "resolvedAtMs" to nowMs),
                SetOptions.merge()
            )
        }.onFailure { Log.w(TAG, "Couldn't record all-clear", it) }
        return true
    }

    private fun alertId(uid: String, session: SafetySession) = "${uid}_${session.stoppedAtMs}"
}
