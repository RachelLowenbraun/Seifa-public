package com.seifa.safety.notify

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import com.seifa.R
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.SmsManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.seifa.safety.CircleDispatch
import com.seifa.safety.CircleMessages
import com.seifa.safety.Resolution
import com.seifa.safety.SafetyCircleGateway
import com.seifa.safety.SafetySession
import com.seifa.safety.data.DriverProfileStore
import com.seifa.safety.data.RoomTelemetryLog
import com.seifa.safety.data.SafetyContactsRepository
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "SafetyCircleSms"
private const val ACTION_SMS_SENT = "com.seifa.safety.SMS_SENT"
private const val ACTION_SMS_DELIVERED = "com.seifa.safety.SMS_DELIVERED"
private const val EXTRA_CONTACT = "contact"
private const val EXTRA_KIND = "kind"
private const val EXTRA_PART = "part"
private const val EXTRA_PARTS = "parts"

/**
 * Sends Safety Circle alerts as SMS straight from the driver's phone.
 *
 * SMS was chosen for the pilot because it needs no backend, no account on
 * the contact's side and no mobile data — only cell signal — and every
 * phone can read it. It does need the SEND_SMS permission, which Google
 * Play only allows for a small set of app types: fine for a pilot
 * installed directly on volunteers' phones, but a Play Store release will
 * need a server-side sender behind this same [SafetyCircleGateway]
 * interface.
 *
 * "Sent" in the returned [CircleDispatch] means handed to the phone's
 * radio. The network's verdict for each message arrives later in
 * [SmsSentReceiver] and is written to the pilot event log.
 */
@Singleton
class SmsSafetyCircleGateway @Inject constructor(
    @ApplicationContext private val context: Context,
    private val contacts: SafetyContactsRepository,
    private val profile: DriverProfileStore
) : SafetyCircleGateway {

    /** In the app's language (English or Hebrew), decided at send time. */
    private val messages get() = CircleMessages(hebrew = com.seifa.AppLanguage.isHebrew(context))
    private val requestCodes = AtomicInteger(5000)

    override suspend fun alertCircle(session: SafetySession, nowMs: Long): CircleDispatch =
        send(messages.smsAlert(profile.current(), session), "ALERT", nowMs)

    override suspend fun sendAllClear(session: SafetySession, resolution: Resolution, nowMs: Long): CircleDispatch =
        send(messages.allClear(profile.current(), resolution, nowMs, session.isTest), "ALL_CLEAR", nowMs)

    override suspend fun sendDrivingAgain(session: SafetySession, nowMs: Long): CircleDispatch =
        send(messages.drivingAgain(profile.current(), nowMs, session.isTest), "DRIVING_AGAIN", nowMs)

    private suspend fun send(text: String, kind: String, nowMs: Long): CircleDispatch {
        val recipients = try {
            contacts.current()
        } catch (e: Exception) {
            Log.e(TAG, "Could not read Safety Circle contacts", e)
            return CircleDispatch(nowMs, 0, 0, context.getString(R.string.err_read_contacts))
        }
        if (recipients.isEmpty()) return CircleDispatch(nowMs, 0, 0, context.getString(R.string.err_no_contacts))
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            return CircleDispatch(nowMs, recipients.size, 0, context.getString(R.string.err_no_sms_permission))
        }

        val sms = smsManager() ?: return CircleDispatch(nowMs, recipients.size, 0, context.getString(R.string.err_no_sms_phone))
        var handedOff = 0
        for ((index, contact) in recipients.withIndex()) {
            try {
                val parts = sms.divideMessage(text)
                val sentIntents = ArrayList(parts.map { statusIntent(ACTION_SMS_SENT, index + 1, kind) })
                // The network's delivery report for each part: "delivered to contact N" in the log.
                val deliveryIntents = ArrayList(parts.mapIndexed { part, _ ->
                    statusIntent(ACTION_SMS_DELIVERED, index + 1, kind, part + 1, parts.size)
                })
                sms.sendMultipartTextMessage(contact.phone, null, parts, sentIntents, deliveryIntents)
                handedOff++
            } catch (e: Exception) {
                Log.e(TAG, "SMS to Safety Circle contact ${contact.id} failed", e)
            }
        }
        val problem = when {
            handedOff == 0 -> context.getString(R.string.err_sms_failed)
            handedOff < recipients.size -> context.getString(R.string.err_sms_some_failed)
            else -> null
        }
        return CircleDispatch(nowMs, recipients.size, handedOff, problem)
    }

    /** Contacts are logged by position in the circle, not by name or number. */
    private fun statusIntent(action: String, contactPosition: Int, kind: String, part: Int = 0, parts: Int = 0): PendingIntent {
        val intent = Intent(context, SmsSentReceiver::class.java)
            .setAction(action)
            .putExtra(EXTRA_CONTACT, contactPosition)
            .putExtra(EXTRA_KIND, kind)
            .putExtra(EXTRA_PART, part)
            .putExtra(EXTRA_PARTS, parts)
        return PendingIntent.getBroadcast(
            context, requestCodes.incrementAndGet(), intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    /** Texts a newly added contact that they're now in the Safety Circle. Null on success, or a reason. */
    /** The invitation text, in the app's language (also used for the WhatsApp invite). */
    fun inviteText(contactName: String): String =
        messages.invite(profile.current(), contactName, com.seifa.rules.SeifaRules.DEFAULT.circle.inviteAppLink, com.seifa.rules.SeifaRules.DEFAULT.circle.inviteSaysAppInTesting)

    fun sendInvite(contactName: String, phone: String): String? {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            return context.getString(R.string.err_no_sms_permission)
        }
        val sms = smsManager() ?: return context.getString(R.string.err_no_sms_phone)
        val text = messages.invite(profile.current(), contactName, com.seifa.rules.SeifaRules.DEFAULT.circle.inviteAppLink, com.seifa.rules.SeifaRules.DEFAULT.circle.inviteSaysAppInTesting)
        return try {
            sms.sendMultipartTextMessage(phone, null, sms.divideMessage(text), null, null)
            null
        } catch (e: Exception) {
            Log.e(TAG, "Invite SMS failed", e)
            context.getString(R.string.err_sms_failed)
        }
    }

    @Suppress("DEPRECATION")
    private fun smsManager(): SmsManager? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        context.getSystemService(SmsManager::class.java)
    } else {
        SmsManager.getDefault()
    }
}

/**
 * Records the network's result for each Safety Circle SMS in the pilot
 * event log: "sent" (left the phone) and, where the carrier supports
 * delivery reports, "delivered" (reached the contact's phone).
 */
@AndroidEntryPoint
class SmsSentReceiver : BroadcastReceiver() {

    @Inject lateinit var telemetry: RoomTelemetryLog

    override fun onReceive(context: Context, intent: Intent) {
        val type: String
        val outcome: String
        when (intent.action) {
            ACTION_SMS_SENT -> {
                type = "CIRCLE_SMS_RESULT"
                outcome = when (resultCode) {
                    Activity.RESULT_OK -> "sent"
                    SmsManager.RESULT_ERROR_NO_SERVICE -> "no_service"
                    SmsManager.RESULT_ERROR_RADIO_OFF -> "radio_off"
                    SmsManager.RESULT_ERROR_NULL_PDU -> "null_pdu"
                    else -> "error_$resultCode"
                }
            }
            ACTION_SMS_DELIVERED -> {
                type = "CIRCLE_SMS_DELIVERY"
                outcome = deliveryOutcome(intent)
            }
            else -> return
        }
        val part = intent.getIntExtra(EXTRA_PART, 0)
        val parts = intent.getIntExtra(EXTRA_PARTS, 0)
        val detail = "kind=${intent.getStringExtra(EXTRA_KIND)} contact=${intent.getIntExtra(EXTRA_CONTACT, 0)} result=$outcome" +
            if (parts > 1) " part=$part/$parts" else ""
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                telemetry.log(System.currentTimeMillis(), type, detail)
            } catch (e: Exception) {
                Log.e(TAG, "Could not log SMS result", e)
            } finally {
                pending.finish()
            }
        }
    }
}

/**
 * Reads the carrier's delivery report. GSM status 0x00-0x1F means the
 * message reached the phone, 0x20-0x3F that the network is still trying,
 * anything higher that it gave up.
 */
private fun deliveryOutcome(intent: Intent): String {
    val pdu = intent.getByteArrayExtra("pdu") ?: return "delivered"
    val status = runCatching {
        val format = intent.getStringExtra("format")
        android.telephony.SmsMessage.createFromPdu(pdu, format).status
    }.getOrNull() ?: return "delivered"
    return when {
        status < 0x20 -> "delivered"
        status < 0x40 -> "pending"
        else -> "failed_$status"
    }
}
