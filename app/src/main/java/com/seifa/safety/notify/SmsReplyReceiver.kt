package com.seifa.safety.notify

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Telephony
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.seifa.R
import com.seifa.safety.data.ContactApprovalStore
import com.seifa.safety.data.SafetyContactsRepository
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import javax.inject.Inject

private const val TAG = "SmsReply"
private const val CHANNEL = "seifa_circle_updates"

/**
 * Confirms a pending Safety Circle contact when they text back YES / כן to
 * the invitation. Only replies from the contact's own number count; other
 * messages are ignored (Seifa never reads anything else).
 */
@AndroidEntryPoint
class SmsReplyReceiver : BroadcastReceiver() {

    @Inject lateinit var contacts: SafetyContactsRepository
    @Inject lateinit var approvals: ContactApprovalStore

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        if (approvals.pending.value.isEmpty()) return
        val messages = runCatching { Telephony.Sms.Intents.getMessagesFromIntent(intent) }.getOrNull() ?: return
        val from = messages.firstOrNull()?.originatingAddress ?: return
        val body = messages.joinToString("") { it.messageBody.orEmpty() }
        if (!isConfirmation(body)) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val match = contacts.current().firstOrNull { sameNumber(it.phone, from) && approvals.isPending(it.id) }
                if (match != null && approvals.approve(match.id)) notifyConfirmed(context, match.name)
            } catch (e: Exception) {
                Log.e(TAG, "Couldn't process reply", e)
            } finally {
                pending.finish()
            }
        }
    }

    private fun notifyConfirmed(context: Context, name: String) {
        val nm = context.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, context.getString(R.string.home_circle), NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_seifa)
            .setContentTitle(context.getString(R.string.circle_confirmed_title))
            .setContentText(context.getString(R.string.circle_confirmed_body, name))
            .setAutoCancel(true)
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(name.hashCode(), n) }
    }

    companion object {
        private val yes = setOf("yes", "y", "ok", "okay", "confirm", "כן", "אישור", "מאשר", "מאשרת", "בסדר")

        internal fun isConfirmation(body: String): Boolean {
            val words = body.lowercase().split(Regex("[^\\p{L}]+")).filter { it.isNotBlank() }
            return words.isNotEmpty() && words.size <= 4 && words.any { it in yes }
        }

        /** Compares the last 9 digits, so 050-123 4567 matches +972 50 123 4567. */
        internal fun sameNumber(a: String, b: String): Boolean {
            val da = a.filter { it.isDigit() }.takeLast(9)
            val db = b.filter { it.isDigit() }.takeLast(9)
            return da.length >= 7 && da == db
        }
    }
}
