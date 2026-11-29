package com.seifa

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.ContactsContract
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat

/**
 * Reads the driver's own name and number from the phone, so they don't
 * have to type them: the number from the SIM, the name from the phone's
 * "Me" contact card. Either can be missing (many SIMs don't store their
 * number), in which case the field stays empty for the driver to fill in.
 */
object OwnProfile {
    data class Found(val name: String, val phone: String)

    val permissions: Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            arrayOf(Manifest.permission.READ_PHONE_NUMBERS, Manifest.permission.READ_CONTACTS)
        else arrayOf(Manifest.permission.READ_PHONE_STATE, Manifest.permission.READ_CONTACTS)

    fun read(context: Context): Found = Found(name = name(context), phone = phone(context))

    private fun granted(context: Context, permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission", "HardwareIds")
    private fun phone(context: Context): String = runCatching {
        val numberPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Manifest.permission.READ_PHONE_NUMBERS else Manifest.permission.READ_PHONE_STATE
        if (!granted(context, numberPermission)) return@runCatching ""
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val sm = context.getSystemService(SubscriptionManager::class.java)
            val id = SubscriptionManager.getDefaultSubscriptionId()
            val n = runCatching { sm.getPhoneNumber(id) }.getOrNull().orEmpty()
            if (n.isNotBlank()) return@runCatching n
            sm.activeSubscriptionInfoList.orEmpty().firstNotNullOfOrNull { info ->
                runCatching { sm.getPhoneNumber(info.subscriptionId) }.getOrNull()?.takeIf { it.isNotBlank() }
            } ?: ""
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(TelephonyManager::class.java)?.line1Number.orEmpty()
        }
    }.getOrDefault("").let(::toLocal)

    private fun name(context: Context): String = runCatching {
        if (!granted(context, Manifest.permission.READ_CONTACTS)) return@runCatching ""
        context.contentResolver.query(
            ContactsContract.Profile.CONTENT_URI,
            arrayOf(ContactsContract.Profile.DISPLAY_NAME),
            null, null, null
        )?.use { c -> if (c.moveToFirst()) c.getString(0).orEmpty() else "" } ?: ""
    }.getOrDefault("")

    /** "+972501234567" → "0501234567", the way people write Israeli numbers. */
    private fun toLocal(number: String): String {
        val n = number.trim()
        return if (n.startsWith("+972")) "0" + n.removePrefix("+972").trimStart() else n
    }
}
