package com.seifa.cloud

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.seifa.R
import com.seifa.safety.data.DriverProfileStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "CircleAlertWatcher"

/** Alerts older than this are history, not something to act on. */
private val ALERT_RELEVANT_MS: Long get() = com.seifa.rules.SeifaRules.DEFAULT.circle.alertVisibleToMembersHours * 3_600_000L

/** Someone in the circle said they're dealing with it. */
data class Responder(val name: String, val phone: String, val atMs: Long)

/** A Safety Circle alert from a driver whose circle this person is in. */
data class MemberAlert(
    val id: String,
    val ownerName: String,
    val ownerPhone: String,
    val active: Boolean,
    val test: Boolean,
    val stoppedAtMs: Long,
    val alertedAtMs: Long,
    val lat: Double?,
    val lng: Double?,
    val responders: List<Responder>,
    /** Phones (without "+") whose Seifa app showed this alert. */
    val received: Set<String> = emptySet(),
    /** Numbers the server picked to text, and how many texts went out / failed. */
    val smsTo: List<String> = emptyList(),
    val textsSent: Int? = null,
    val textsFailed: Int? = null
) {
    val hasLocation: Boolean get() = lat != null && lng != null
}

/** A short message between the driver's circle members during an alert. */
data class AlertNote(val id: String, val authorName: String, val authorPhone: String, val text: String, val atMs: Long)

/** A driver whose Safety Circle this person belongs to. */
data class CircleMembership(val ownerName: String, val ownerPhone: String)

/**
 * The "circle member" side of Seifa: while the app runs (it always does,
 * for drive monitoring), listens live for Safety Circle alerts that list
 * this person's confirmed number, and raises an urgent alarm-style
 * notification that opens [com.seifa.safety.ui.MemberAlertActivity].
 * No server is needed for this; push notifications will be added as a
 * second path for phones where the app isn't running.
 */
@Singleton
class CircleAlertWatcher @Inject constructor(
    @ApplicationContext private val context: Context,
    private val account: CloudAccount,
    private val profiles: DriverProfileStore
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val db: FirebaseFirestore? = runCatching { FirebaseFirestore.getInstance() }.getOrNull()
    private val prefs = context.getSharedPreferences("seifa_member_alerts", Context.MODE_PRIVATE)

    private val _alerts = MutableStateFlow<List<MemberAlert>>(emptyList())
    /** Recent alerts from circles this person is in (active first). */
    val alerts: StateFlow<List<MemberAlert>> = _alerts.asStateFlow()

    private val _memberOf = MutableStateFlow<List<CircleMembership>>(emptyList())
    val memberOf: StateFlow<List<CircleMembership>> = _memberOf.asStateFlow()

    private val _ownAlerts = MutableStateFlow<List<MemberAlert>>(emptyList())
    /** This driver's own active alerts, with who in the circle is responding. */
    val ownAlerts: StateFlow<List<MemberAlert>> = _ownAlerts.asStateFlow()
    private var ownListener: ListenerRegistration? = null

    private var alertListener: ListenerRegistration? = null
    private var circleListener: ListenerRegistration? = null
    private var started = false

    fun start() {
        if (started || db == null) return
        started = true
        createChannel(context)
        scope.launch {
            account.phone.collect { phone -> listen(phone) }
        }
    }

    fun alert(id: String): MemberAlert? = _alerts.value.firstOrNull { it.id == id }

    /** "I'm on my way": tells the driver and the rest of the circle. */
    fun respond(alertId: String) {
        val phone = account.phone.value ?: return
        val name = profiles.current().name.trim().ifBlank { phone }
        db?.collection("alerts")?.document(alertId)?.update(
            mapOf(
                "responders.${phone.removePrefix("+")}" to mapOf("name" to name, "phone" to phone, "at" to System.currentTimeMillis()),
                "updatedAt" to FieldValue.serverTimestamp()
            )
        )?.addOnFailureListener { Log.w(TAG, "Couldn't record response", it) }
    }

    /** True once this person has said they're on their way. */
    fun iResponded(alert: MemberAlert): Boolean = alert.responders.any { it.phone == account.phone.value }

    private fun listen(phone: String?) {
        alertListener?.remove(); alertListener = null
        circleListener?.remove(); circleListener = null
        ownListener?.remove(); ownListener = null
        _ownAlerts.value = emptyList()
        _alerts.value = emptyList()
        _memberOf.value = emptyList()
        val db = db ?: return
        if (phone == null) return
        val myUid = account.uid

        alertListener = db.collection("alerts").whereArrayContains("memberPhones", phone)
            .addSnapshotListener { snap, error ->
                if (error != null) { Log.w(TAG, "Alert listener failed", error); return@addSnapshotListener }
                val now = System.currentTimeMillis()
                val list = snap?.documents.orEmpty()
                    .filter { it.getString("ownerUid") != myUid }
                    .mapNotNull { parse(it) }
                    .filter { now - it.alertedAtMs < ALERT_RELEVANT_MS }
                    .sortedWith(compareByDescending<MemberAlert> { it.active }.thenByDescending { it.alertedAtMs })
                _alerts.value = list
                list.forEach { notifyIfNew(it) }
            }

        if (myUid != null) {
            ownListener = db.collection("alerts").whereEqualTo("ownerUid", myUid)
                .addSnapshotListener { snap, error ->
                    if (error != null) { Log.w(TAG, "Own-alert listener failed", error); return@addSnapshotListener }
                    val now = System.currentTimeMillis()
                    _ownAlerts.value = snap?.documents.orEmpty().mapNotNull { parse(it) }
                        .filter { it.active && now - it.alertedAtMs < ALERT_RELEVANT_MS }
                }
        }

        circleListener = db.collection("circles").whereArrayContains("memberPhones", phone)
            .addSnapshotListener { snap, error ->
                if (error != null) { Log.w(TAG, "Circle listener failed", error); return@addSnapshotListener }
                _memberOf.value = snap?.documents.orEmpty()
                    .filter { it.id != myUid }
                    .map { CircleMembership(it.getString("ownerName").orEmpty(), it.getString("ownerPhone").orEmpty()) }
            }
    }

    @Suppress("UNCHECKED_CAST")
    private fun parse(doc: DocumentSnapshot): MemberAlert? = runCatching {
        val car = doc.get("car") as? Map<String, Any?>
        val responders = (doc.get("responders") as? Map<String, Any?>).orEmpty().values.mapNotNull { v ->
            val m = v as? Map<String, Any?> ?: return@mapNotNull null
            Responder(m["name"] as? String ?: "", m["phone"] as? String ?: "", (m["at"] as? Number)?.toLong() ?: 0L)
        }.sortedBy { it.atMs }
        MemberAlert(
            id = doc.id,
            ownerName = doc.getString("ownerName").orEmpty(),
            ownerPhone = doc.getString("ownerPhone").orEmpty(),
            active = doc.getString("status") == "active",
            test = doc.getBoolean("test") == true,
            stoppedAtMs = doc.getLong("stoppedAtMs") ?: 0L,
            alertedAtMs = doc.getLong("alertedAtMs") ?: 0L,
            lat = (car?.get("lat") as? Number)?.toDouble(),
            lng = (car?.get("lng") as? Number)?.toDouble(),
            responders = responders,
            received = (doc.get("received") as? Map<String, Any?>).orEmpty().keys,
            smsTo = (doc.get("smsTo") as? List<*>).orEmpty().filterIsInstance<String>(),
            textsSent = (((doc.get("sms") as? Map<*, *>)?.get("alert") as? Map<*, *>)?.get("sent") as? Number)?.toInt(),
            textsFailed = (((doc.get("sms") as? Map<*, *>)?.get("alert") as? Map<*, *>)?.get("failed") as? Number)?.toInt()
        )
    }.onFailure { Log.w(TAG, "Bad alert ${doc.id}", it) }.getOrNull()

    /** An alert or all-clear that arrived as a push notification (the app may have been closed). */
    fun notifyFromPush(data: Map<String, String>) {
        createChannel(context)
        val id = data["alertId"] ?: return
        val alert = MemberAlert(
            id = id,
            ownerName = data["ownerName"].orEmpty(),
            ownerPhone = data["ownerPhone"].orEmpty(),
            active = data["type"] == "alert",
            test = data["test"] == "true",
            stoppedAtMs = data["stoppedAtMs"]?.toLongOrNull() ?: System.currentTimeMillis(),
            alertedAtMs = data["alertedAtMs"]?.toLongOrNull() ?: System.currentTimeMillis(),
            lat = data["lat"]?.toDoubleOrNull(),
            lng = data["lng"]?.toDoubleOrNull(),
            responders = emptyList()
        )
        // Show it straight away; the live listener fills in the rest when the screen opens.
        if (_alerts.value.none { it.id == id }) _alerts.value = listOf(alert) + _alerts.value
        notifyIfNew(alert)
    }

    /** Live notes for one alert. */
    fun notes(alertId: String): kotlinx.coroutines.flow.Flow<List<AlertNote>> = kotlinx.coroutines.flow.callbackFlow {
        val reg = db?.collection("alerts")?.document(alertId)?.collection("notes")
            ?.orderBy("at")
            ?.addSnapshotListener { snap, error ->
                if (error != null) { Log.w(TAG, "Notes listener failed", error); return@addSnapshotListener }
                trySend(snap?.documents.orEmpty().map { d ->
                    AlertNote(
                        d.id, d.getString("authorName").orEmpty(), d.getString("authorPhone").orEmpty(),
                        d.getString("text").orEmpty(), d.getLong("at") ?: 0L
                    )
                })
            }
        awaitClose { reg?.remove() }
    }

    /** Posts a note visible to the driver and everyone in the circle. */
    fun postNote(alertId: String, text: String) {
        val phone = account.phone.value ?: return
        val clean = text.trim().take(500)
        if (clean.isEmpty()) return
        db?.collection("alerts")?.document(alertId)?.collection("notes")?.add(
            mapOf(
                "authorUid" to account.uid,
                "authorName" to profiles.current().name.trim().ifBlank { phone },
                "authorPhone" to phone,
                "text" to clean,
                "at" to System.currentTimeMillis()
            )
        )?.addOnFailureListener { Log.w(TAG, "Couldn't post note", it) }
    }

    /** One urgent notification when an alert starts, one "all clear" when it ends. */
    private fun notifyIfNew(alert: MemberAlert) {
        val alertedKey = "alerted_${alert.id}"
        val clearedKey = "cleared_${alert.id}"
        val nm = context.getSystemService(NotificationManager::class.java)
        if (alert.active && !prefs.getBoolean(alertedKey, false)) {
            prefs.edit().putBoolean(alertedKey, true).apply()
            runCatching { nm.notify(alert.id.hashCode(), buildAlert(alert)) }.onFailure { Log.w(TAG, "Notify failed", it) }
        } else if (!alert.active && prefs.getBoolean(alertedKey, false) && !prefs.getBoolean(clearedKey, false)) {
            prefs.edit().putBoolean(clearedKey, true).apply()
            runCatching { nm.notify(alert.id.hashCode(), buildAllClear(alert)) }
        }
    }

    private fun openIntent(alert: MemberAlert): PendingIntent = PendingIntent.getActivity(
        context, alert.id.hashCode(),
        Intent(context, com.seifa.safety.ui.MemberAlertActivity::class.java)
            .putExtra(com.seifa.safety.ui.MemberAlertActivity.EXTRA_ALERT_ID, alert.id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun buildAlert(alert: MemberAlert): Notification {
        val minutes = ((System.currentTimeMillis() - alert.stoppedAtMs) / 60_000L).coerceAtLeast(0).toInt()
        val prefix = if (alert.test) context.getString(R.string.member_alert_test_prefix) else ""
        val title = prefix + context.getString(R.string.member_alert_notif_title, alert.ownerName)
        val body = context.getString(R.string.member_alert_notif_body, alert.ownerName, minutes)
        val open = openIntent(alert)
        val call = PendingIntent.getActivity(
            context, alert.id.hashCode() + 1,
            Intent(Intent.ACTION_DIAL, Uri.parse("tel:${alert.ownerPhone}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE
        )
        val b = NotificationCompat.Builder(context, CIRCLE_ALERT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_seifa)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(open)
            .setFullScreenIntent(open, true)
            .setAutoCancel(true)
            .addAction(0, context.getString(R.string.member_alert_call, alert.ownerName), call)
            .addAction(0, context.getString(R.string.member_alert_open), open)
        mapsIntent(alert)?.let { maps ->
            b.addAction(0, context.getString(R.string.member_alert_navigate), PendingIntent.getActivity(
                context, alert.id.hashCode() + 2, maps.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE
            ))
        }
        // Keeps ringing until the person looks at it.
        return b.build().apply { flags = flags or Notification.FLAG_INSISTENT }
    }

    private fun buildAllClear(alert: MemberAlert): Notification =
        NotificationCompat.Builder(context, CIRCLE_ALERT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_seifa)
            .setContentTitle(context.getString(R.string.member_alert_clear_notif, alert.ownerName))
            .setContentText(context.getString(R.string.member_alert_clear_body, alert.ownerName))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setSilent(true)
            .setContentIntent(openIntent(alert))
            .setAutoCancel(true)
            .build()

    companion object {
        /** Google Maps (or any maps app) at the car. */
        fun mapsIntent(alert: MemberAlert): Intent? {
            if (!alert.hasLocation) return null
            return Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/maps/search/?api=1&query=${alert.lat},${alert.lng}"))
        }

        /** Loud, alarm-style channel: these alerts are about a child's safety. */
        fun createChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CIRCLE_ALERT_CHANNEL_ID) != null) return
            nm.createNotificationChannel(
                NotificationChannel(CIRCLE_ALERT_CHANNEL_ID, context.getString(R.string.circle_push_channel), NotificationManager.IMPORTANCE_HIGH).apply {
                    setSound(
                        RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM),
                        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
                    )
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 800, 400, 800, 400, 800)
                    setBypassDnd(true)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }
            )
        }
    }
}
