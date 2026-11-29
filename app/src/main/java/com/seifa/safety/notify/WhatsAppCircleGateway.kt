package com.seifa.safety.notify

import android.content.Context
import com.seifa.R
import android.telephony.TelephonyManager
import android.util.Log
import com.seifa.safety.CircleDispatch
import com.seifa.safety.CircleMessages
import com.seifa.safety.Resolution
import com.seifa.safety.SafetyCircleGateway
import com.seifa.safety.SafetySession
import com.seifa.safety.data.DriverProfileStore
import com.seifa.safety.data.RoomTelemetryLog
import com.seifa.safety.data.SafetyContactsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "WhatsAppCircle"

/**
 * Seifa's WhatsApp sender (Meta WhatsApp Cloud API). Built into the app,
 * so the driver never has to look it up. Currently Meta's test number
 * +1 555 652 2911; replace with Seifa's own registered number later.
 */
const val META_PHONE_NUMBER_ID = "1482900081563253"
/** The same number as people see it, for invitations. */
const val SEIFA_WHATSAPP_DISPLAY = "+1 555 652 2911"
const val SEIFA_WHATSAPP_LINK = "https://wa.me/15556522911"
private const val GRAPH_VERSION = "v21.0"
/** Template names to create in WhatsApp Manager (English + Hebrew versions of each). */
const val ALERT_TEMPLATE = "seifa_alert"
const val ALL_CLEAR_TEMPLATE = "seifa_all_clear"

data class WhatsAppSettings(
    val enabled: Boolean = false,
    /** Meta access token (temporary from "Try it out", or a permanent System User token). */
    val accessToken: String = "",
    /**
     * Approved alert template (Meta WhatsApp Manager). Body variables:
     * {{1}} driver, {{2}} time stopped, {{3}} map link. The all-clear uses
     * [ALL_CLEAR_TEMPLATE] ({{1}} driver, {{2}} time).
     */
    val templateName: String = ALERT_TEMPLATE,
    /** Used to turn local numbers like 050… into 972 50…. */
    val countryCode: String = "972"
) {
    val ready: Boolean get() = enabled && accessToken.isNotBlank()
}

/**
 * WhatsApp settings for testing. NOTE: keeping the access token on the
 * phone is only acceptable for a private pilot — a release must send
 * through Seifa's own server so the token never ships in the app.
 */
@Singleton
class WhatsAppSettingsStore @Inject constructor(@ApplicationContext context: Context) {
    private val prefs = context.getSharedPreferences("seifa_whatsapp_meta", Context.MODE_PRIVATE)
    private val _settings = MutableStateFlow(read(context))
    val settings: StateFlow<WhatsAppSettings> = _settings.asStateFlow()

    /** What happened the last time Seifa sent on WhatsApp (shown in the app). */
    private val _lastResult = MutableStateFlow(prefs.getString("last_result", null))
    val lastResult: StateFlow<String?> = _lastResult.asStateFlow()

    fun recordResult(text: String) {
        prefs.edit().putString("last_result", text).apply()
        _lastResult.value = text
    }

    fun save(s: WhatsAppSettings) {
        val clean = s.copy(accessToken = s.accessToken.trim(), templateName = s.templateName.trim())
        prefs.edit()
            .putBoolean("enabled", clean.enabled)
            .putString("token", clean.accessToken)
            .putString("template", clean.templateName)
            .apply()
        _settings.value = clean
    }

    private fun read(context: Context) = WhatsAppSettings(
        enabled = prefs.getBoolean("enabled", false),
        accessToken = prefs.getString("token", "") ?: "",
        templateName = prefs.getString("template", null)?.ifBlank { null } ?: ALERT_TEMPLATE,
        countryCode = defaultCountryCode(context)
    )

    private fun defaultCountryCode(context: Context): String {
        val iso = runCatching { context.getSystemService(TelephonyManager::class.java)?.simCountryIso }.getOrNull()
            ?.lowercase(Locale.US)
        return when (iso) {
            "us", "ca" -> "1"
            "gb" -> "44"
            "fr" -> "33"
            "de" -> "49"
            "au" -> "61"
            else -> "972"
        }
    }
}

/** "050-123 4567" → "+972501234567"; "+1 (555) 010-0000" → "+15550100000". */
internal fun toE164(phone: String, countryCode: String): String? {
    val trimmed = phone.trim()
    val digits = trimmed.filter { it.isDigit() }
    if (digits.length < 6) return null
    return when {
        trimmed.startsWith("+") -> "+$digits"
        digits.startsWith("00") -> "+" + digits.drop(2)
        digits.startsWith("0") -> "+$countryCode" + digits.drop(1)
        else -> "+$digits"
    }
}

/** Sends WhatsApp messages through Meta's WhatsApp Cloud API. */
@Singleton
class MetaWhatsAppSender @Inject constructor() {

    /**
     * Sends [body] as a text message, or the approved template with
     * [templateVars] when one is set. Returns null on success, or a reason.
     */
    suspend fun send(
        settings: WhatsAppSettings,
        toE164: String,
        body: String,
        templateName: String?,
        templateVars: List<String>?,
        hebrew: Boolean,
        test: Boolean = false
    ): String? {
        if (test) {
            // Meta accepts free text even when it can't deliver it (no chat in the
            // last 24 hours), so a "sent" test would prove nothing. Use our template,
            // or Meta's built-in hello_world template while ours awaits approval.
            if (!templateName.isNullOrBlank() && templateVars != null) {
                post(settings, template(toE164, templateName, templateVars, hebrew)) ?: return null
            }
            return post(settings, helloWorld(toE164))
        }
        // The approved template reaches anyone; free text only reaches people
        // who wrote to the number in the last 24 hours. Try the template first
        // and fall back to text (e.g. while the template awaits approval).
        if (!templateName.isNullOrBlank() && templateVars != null) {
            var viaTemplate = post(settings, template(toE164, templateName, templateVars, hebrew)) ?: return null
            // The template may only be approved in the other language so far.
            if (viaTemplate.contains("132001")) {
                viaTemplate = post(settings, template(toE164, templateName, templateVars, !hebrew)) ?: return null
            }
            val viaText = post(settings, text(toE164, body)) ?: return null
            return "$viaTemplate | $viaText"
        }
        return post(settings, text(toE164, body))
    }

    /** Meta's pre-approved sample template, available on every test number. */
    private fun helloWorld(to: String) = JSONObject()
        .put("messaging_product", "whatsapp")
        .put("to", to.removePrefix("+"))
        .put("type", "template")
        .put("template", JSONObject().put("name", "hello_world").put("language", JSONObject().put("code", "en_US")))

    private fun text(to: String, body: String) = JSONObject()
        .put("messaging_product", "whatsapp")
        .put("to", to.removePrefix("+"))
        .put("type", "text")
        .put("text", JSONObject().put("preview_url", true).put("body", body))

    private fun template(to: String, name: String, vars: List<String>, hebrew: Boolean) = JSONObject()
        .put("messaging_product", "whatsapp")
        .put("to", to.removePrefix("+"))
        .put("type", "template")
        .put(
            "template", JSONObject()
                .put("name", name)
                .put("language", JSONObject().put("code", if (hebrew) "he" else "en"))
                .put(
                    "components", JSONArray().put(
                        JSONObject().put("type", "body").put(
                            "parameters",
                            JSONArray().apply { vars.forEach { put(JSONObject().put("type", "text").put("text", it)) } }
                        )
                    )
                )
        )

    /** Plain-language reasons for the errors a tester is most likely to hit. */
    private fun explain(code: Int, raw: String): String = when (code) {
        190 -> "WhatsApp: the access token has expired or is wrong — paste a new one from Meta."
        131030 -> "WhatsApp: this number isn't on the test number's recipient list — add it under \"Try it out\" in Meta."
        132001 -> "WhatsApp: the message template isn't approved yet."
        100 -> "WhatsApp: Meta rejected the request ($raw)."
        else -> "WhatsApp error $code: $raw"
    }

    private suspend fun post(settings: WhatsAppSettings, payload: JSONObject): String? = withContext(Dispatchers.IO) {
        try {
            val url = URL("https://graph.facebook.com/$GRAPH_VERSION/$META_PHONE_NUMBER_ID/messages")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = 15_000
                doOutput = true
                setRequestProperty("Authorization", "Bearer ${settings.accessToken}")
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write(payload.toString().toByteArray()) }
            val code = conn.responseCode
            if (code in 200..299) {
                conn.inputStream.close()
                null
            } else {
                val err = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                val e = runCatching { JSONObject(err).getJSONObject("error") }.getOrNull()
                Log.w(TAG, "Meta $code: $err")
                explain(e?.optInt("code") ?: code, e?.optString("message").orEmpty())
            }
        } catch (e: Exception) {
            Log.e(TAG, "WhatsApp send failed", e)
            "WhatsApp couldn't connect (${e.javaClass.simpleName})"
        }
    }
}

/**
 * The Safety Circle over WhatsApp (Meta Cloud API), sent alongside SMS. Needs
 * mobile data; SMS remains the channel that works with signal only.
 */
@Singleton
class WhatsAppCircleGateway @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settingsStore: WhatsAppSettingsStore,
    private val sender: MetaWhatsAppSender,
    private val contacts: SafetyContactsRepository,
    private val profile: DriverProfileStore,
    private val telemetry: RoomTelemetryLog
) : SafetyCircleGateway {

    private val hebrew get() = com.seifa.AppLanguage.isHebrew(context)
    private val messages get() = CircleMessages(hebrew = hebrew)
    private val timeFormat = DateTimeFormatter.ofPattern("HH:mm", Locale.getDefault())

    override suspend fun alertCircle(session: SafetySession, nowMs: Long): CircleDispatch {
        val driver = profile.current()
        val link = session.vehicle?.let {
            "https://maps.google.com/?q=%.6f,%.6f".format(Locale.US, it.location.latitude, it.location.longitude)
        } ?: if (hebrew) "מיקום לא ידוע" else "location unknown"
        val vars = listOf(
            (if (session.isTest) (if (hebrew) "בדיקה - " else "TEST - ") else "") +
                driver.name.ifBlank { if (hebrew) "משתמש/ת Seifa" else "A Seifa user" },
            timeFormat.format(Instant.ofEpochMilli(session.stoppedAtMs).atZone(ZoneId.systemDefault())),
            link
        )
        return send(messages.alert(driver, session), settingsStore.settings.value.templateName, vars, "ALERT", nowMs)
    }

    override suspend fun sendAllClear(session: SafetySession, resolution: Resolution, nowMs: Long): CircleDispatch =
        // All-clear is free text; a template-only setup outside the 24-hour window may not deliver it.
        send(
            messages.allClear(profile.current(), resolution, nowMs, session.isTest),
            ALL_CLEAR_TEMPLATE,
            listOf(
                (if (session.isTest) (if (hebrew) "בדיקה - " else "TEST - ") else "") +
                    profile.current().name.ifBlank { if (hebrew) "הנהג/ת" else "The driver" },
                timeFormat.format(Instant.ofEpochMilli(nowMs).atZone(ZoneId.systemDefault()))
            ),
            "ALL_CLEAR", nowMs
        )

    /** Free text: reaches contacts who have chatted in the last 24 hours (e.g. replied to the alert). */
    override suspend fun sendDrivingAgain(session: SafetySession, nowMs: Long): CircleDispatch =
        send(messages.drivingAgain(profile.current(), nowMs, session.isTest), null, null, "DRIVING_AGAIN", nowMs)

    /** Sends a test message to everyone in the circle; returns null or a reason. */
    suspend fun sendTestMessage(nowMs: Long): String? {
        val name = profile.current().name.ifBlank { if (hebrew) "משתמש/ת Seifa" else "A Seifa user" }
        val text = if (hebrew) "בדיקת SEIFA: $name מגדיר/ה את Seifa והוסיף/ה אותך למעגל הביטחון. אין צורך בפעולה."
        else "SEIFA TEST: $name is setting up Seifa and added you to their Safety Circle. No action needed."
        // Uses the alert template marked as a test, so it arrives even without a recent chat.
        val vars = listOf(
            (if (hebrew) "בדיקה - " else "TEST - ") + name,
            timeFormat.format(Instant.ofEpochMilli(nowMs).atZone(ZoneId.systemDefault())),
            if (hebrew) "(בדיקה, אין מיקום)" else "(test, no location)"
        )
        val d = send(text, settingsStore.settings.value.templateName, vars, "TEST", nowMs)
        return d.problem ?: if (d.contactsSent == 0) context.getString(R.string.err_wa_nothing) else null
    }

    private suspend fun send(body: String, templateName: String?, vars: List<String>?, kind: String, nowMs: Long): CircleDispatch {
        val settings = settingsStore.settings.value
        if (!settings.ready) {
            if (kind == "ALERT") settingsStore.recordResult(context.getString(R.string.err_wa_not_setup))
            return CircleDispatch(nowMs, 0, 0, context.getString(R.string.err_wa_not_setup))
        }
        val recipients = runCatching { contacts.current() }.getOrElse { emptyList() }
        if (recipients.isEmpty()) return CircleDispatch(nowMs, 0, 0, context.getString(R.string.err_no_contacts))
        val results = coroutineScope {
            recipients.mapIndexed { i, c ->
                async {
                    val to = toE164(c.phone, settings.countryCode) ?: return@async "Bad number"
                    val r = sender.send(settings, to, body, templateName, vars, hebrew, test = kind == "TEST")
                    runCatching {
                        telemetry.log(System.currentTimeMillis(), "CIRCLE_WHATSAPP_RESULT", "kind=$kind contact=${i + 1} result=${r ?: "accepted"}")
                    }
                    r
                }
            }.map { it.await() }
        }
        val sent = results.count { it == null }
        val label = when (kind) { "ALERT" -> "Alert"; "ALL_CLEAR" -> "All-clear"; "DRIVING_AGAIN" -> "Driving again"; else -> "Test" }
        val at = timeFormat.format(Instant.ofEpochMilli(nowMs).atZone(ZoneId.systemDefault()))
        settingsStore.recordResult(
            "$label $at: $sent/${recipients.size} accepted by WhatsApp" +
                results.firstOrNull { it != null }?.let { " — $it" }.orEmpty()
        )
        val problem = when {
            sent == 0 -> results.firstOrNull { it != null }
            sent < recipients.size -> context.getString(R.string.err_wa_some_failed)
            else -> null
        }
        return CircleDispatch(nowMs, recipients.size, sent, problem)
    }
}

/**
 * Sends every Safety Circle message by text and, when set up, WhatsApp too.
 *
 * Pilot builds text from the driver's phone ([SmsSafetyCircleGateway]).
 * Google Play builds ([BuildConfig.SERVER_SMS]) can't, so the alert is
 * recorded in the cloud and the server texts the circle (Twilio); that
 * needs the driver signed in and a data connection.
 */
@Singleton
class CombinedSafetyCircleGateway @Inject constructor(
    private val sms: SmsSafetyCircleGateway,
    private val whatsApp: WhatsAppCircleGateway,
    private val settings: WhatsAppSettingsStore,
    private val cloud: com.seifa.cloud.CloudSync,
    private val contacts: SafetyContactsRepository,
    @ApplicationContext private val context: Context
) : SafetyCircleGateway {

    private val serverSms get() = com.seifa.BuildConfig.SERVER_SMS

    override suspend fun alertCircle(session: SafetySession, nowMs: Long): CircleDispatch {
        // Also recorded in the cloud for members who have the Seifa app (best effort).
        val recorded = runCatching { cloud.alertStarted(session, nowMs) }.getOrDefault(false)
        return combine(nowMs, { viaText(nowMs, recorded) { sms.alertCircle(session, nowMs) } }, { whatsApp.alertCircle(session, nowMs) })
    }

    override suspend fun sendAllClear(session: SafetySession, resolution: Resolution, nowMs: Long): CircleDispatch {
        val recorded = runCatching { cloud.alertResolved(session, resolution, nowMs) }.getOrDefault(false)
        return combine(nowMs, { viaText(nowMs, recorded) { sms.sendAllClear(session, resolution, nowMs) } }, { whatsApp.sendAllClear(session, resolution, nowMs) })
    }

    override suspend fun sendDrivingAgain(session: SafetySession, nowMs: Long): CircleDispatch {
        val recorded = runCatching { cloud.drivingAgain(session, nowMs) }.getOrDefault(false)
        return combine(nowMs, { viaText(nowMs, recorded) { sms.sendDrivingAgain(session, nowMs) } }, { whatsApp.sendDrivingAgain(session, nowMs) })
    }

    /**
     * Texts from the phone (pilot), or — Google Play — hands the alert to
     * the server. Then nobody counts as reached yet: the alert screen shows
     * who really was, live (their app showed it, or the server texted them).
     */
    private suspend fun viaText(nowMs: Long, recorded: Boolean, fromPhone: suspend () -> CircleDispatch): CircleDispatch {
        if (!serverSms) return fromPhone()
        val count = runCatching { contacts.current().size }.getOrDefault(0)
        if (count == 0) return CircleDispatch(nowMs, 0, 0, context.getString(R.string.err_no_contacts))
        return if (recorded) CircleDispatch(nowMs, count, 0, viaServer = true)
        else CircleDispatch(nowMs, count, 0, context.getString(R.string.err_server_sms_signed_out))
    }

    private suspend fun combine(
        nowMs: Long,
        viaSms: suspend () -> CircleDispatch,
        viaWhatsApp: suspend () -> CircleDispatch
    ): CircleDispatch = coroutineScope {
        val a = async { runCatching { viaSms() }.getOrElse { CircleDispatch(nowMs, 0, 0, "Text messages could not be sent") } }
        val b = if (settings.settings.value.ready) {
            async { runCatching { viaWhatsApp() }.getOrElse { CircleDispatch(nowMs, 0, 0, "WhatsApp could not be sent") } }
        } else null
        val s = a.await()
        val w = b?.await() ?: return@coroutineScope s
        val reached = maxOf(s.contactsSent, w.contactsSent)
        CircleDispatch(
            atMs = nowMs,
            contactsAttempted = maxOf(s.contactsAttempted, w.contactsAttempted),
            contactsSent = reached,
            problem = if (reached == 0) listOfNotNull(s.problem, w.problem).joinToString("; ").ifBlank { null } else null,
            viaServer = s.viaServer
        )
    }
}
