package com.seifa

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import com.seifa.safety.notify.toE164

/**
 * The Safety Circle invitation sent from the driver's own WhatsApp: Seifa
 * opens the driver's chat with the contact with the invitation already
 * typed, and the driver taps Send. (WhatsApp doesn't let apps send from a
 * personal account by themselves.) Falls back to SMS when WhatsApp isn't
 * installed.
 */
object WhatsAppInvite {
    private val PACKAGES = listOf("com.whatsapp", "com.whatsapp.w4b")

    /** The installed WhatsApp (personal first, then Business), or null. */
    fun installedPackage(context: Context): String? = PACKAGES.firstOrNull { pkg ->
        runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(pkg, 0)
            true
        }.getOrDefault(false)
    }

    fun isAvailable(context: Context): Boolean = installedPackage(context) != null

    /** Opens the chat with [phone] with [text] typed in. Returns false if it couldn't. */
    fun open(context: Context, phone: String, text: String, countryCode: String): Boolean {
        val pkg = installedPackage(context) ?: return false
        val e164 = toE164(phone, countryCode) ?: return false
        val uri = Uri.parse("https://wa.me/${e164.removePrefix("+")}?text=${Uri.encode(text)}")
        val intent = Intent(Intent.ACTION_VIEW, uri).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent); true }.getOrElse {
            // Some builds don't take wa.me links directly: let the system choose.
            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true }
                .getOrDefault(false)
        }
    }
}

/** An invitation waiting for the driver to send it on WhatsApp. */
data class PendingInvite(val contactId: Long, val name: String, val phone: String, val text: String)

