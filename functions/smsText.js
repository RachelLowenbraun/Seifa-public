/**
 * Safety Circle text messages sent by the server (Google Play builds).
 * Same wording as the app's CircleMessages, so pilot and Play users'
 * circles get identical texts. Kept short: SMS splits long texts, and
 * Hebrew uses 70 characters per part.
 */

function time(ms, timeZone) {
  try {
    return new Intl.DateTimeFormat("en-GB", {hour: "2-digit", minute: "2-digit", hour12: false, timeZone}).format(new Date(ms));
  } catch (e) {
    return new Intl.DateTimeFormat("en-GB", {hour: "2-digit", minute: "2-digit", hour12: false, timeZone: "Asia/Jerusalem"}).format(new Date(ms));
  }
}

function carLink(car) {
  if (!car || car.lat == null || car.lng == null) return null;
  return `maps.google.com/?q=${Number(car.lat).toFixed(5)},${Number(car.lng).toFixed(5)}`;
}

/** The alert: who, when, call them, where the car is. */
function alertText(a) {
  const he = a.lang === "iw" || a.lang === "he";
  const at = time(a.stoppedAtMs, a.timeZone);
  const car = carLink(a.car);
  const phone = a.ownerPhone || "";
  if (he) {
    const name = a.ownerName || "נהג/ת";
    return (a.test ? "בדיקה בלבד! " : "") +
      `SEIFA: ${name} עצר/ה ב-${at} ולא אישר/ה שכולם יצאו מהרכב.` +
      (phone ? ` התקשרו ${phone}.` : "") +
      (car ? ` הרכב: ${car}` : " מיקום הרכב לא ידוע.");
  }
  const name = a.ownerName || "A Seifa driver";
  return (a.test ? "TEST ONLY! " : "") +
    `SEIFA ALERT: ${name} stopped at ${at} and hasn't confirmed everyone is out of the car.` +
    (phone ? ` Call ${phone}.` : "") +
    (car ? ` Car: ${car}` : " Car location unknown.");
}

/** The situation is resolved, worded by how. */
function allClearText(a) {
  const he = a.lang === "iw" || a.lang === "he";
  const at = time(a.resolvedAtMs || Date.now(), a.timeZone);
  const r = a.resolution;
  if (he) {
    const name = a.ownerName || "הנהג/ת";
    const prefix = a.test ? "בדיקת SEIFA - " : "";
    if (r === "DRIVING_RESUMED") return prefix + `עדכון SEIFA: הרכב של ${name} חזר לנסוע בשעה ${at} — הם חזרו לרכב. אין צורך בפעולה נוספת.`;
    if (r === "MONITORING_STOPPED") return prefix + `עדכון SEIFA: ${name} כיבה/תה את Seifa בשעה ${at} בלי לאשר. אנא ודאו שהשגתם אותם.`;
    return prefix + `עדכון SEIFA: ${name} אישר/ה בשעה ${at} שהילד בטוח ושכולם יצאו מהרכב. אין צורך בפעולה נוספת. תודה.`;
  }
  const name = a.ownerName || "The driver";
  const prefix = a.test ? "SEIFA TEST - " : "";
  if (r === "DRIVING_RESUMED") return prefix + `SEIFA UPDATE: ${name}'s car started moving again at ${at} — they're back with the car. No further action needed.`;
  if (r === "MONITORING_STOPPED") return prefix + `SEIFA UPDATE: ${name} turned Seifa off at ${at} without confirming. Please make sure you've reached them.`;
  return prefix + `SEIFA UPDATE: ${name} confirmed at ${at} that everyone is out of the car. No further action needed. Thank you.`;
}

/** Moving again but not confirmed: never an all-clear. */
function drivingAgainText(a) {
  const he = a.lang === "iw" || a.lang === "he";
  const at = time(a.drivingAgainAtMs || Date.now(), a.timeZone);
  if (he) {
    const name = a.ownerName || "הנהג/ת";
    return (a.test ? "בדיקת SEIFA - " : "") +
      `עדכון SEIFA: הרכב של ${name} חזר לנסוע בשעה ${at}, אבל ${name} עדיין לא אישר/ה שכולם בסדר. המשיכו לנסות להשיג אותם.`;
  }
  const name = a.ownerName || "The driver";
  return (a.test ? "SEIFA TEST - " : "") +
    `SEIFA UPDATE: ${name}'s car started moving again at ${at}, but ${name} still hasn't confirmed everyone is OK. Please keep trying to reach them.`;
}

/**
 * Which text (if any) this change of the alert document calls for:
 * "alert" when it becomes active, "drivingAgain" when the car moves off
 * unconfirmed, "allClear" when it is resolved.
 */
function whatToSend(before, after) {
  if (!after || after.serverSms !== true) return null;
  const was = before || {};
  if (after.status === "active" && was.status !== "active") return "alert";
  if (after.status === "resolved" && was.status !== "resolved") return "allClear";
  if (after.status === "active" && after.drivingAgainAtMs && after.drivingAgainAtMs !== was.drivingAgainAtMs) return "drivingAgain";
  return null;
}

function textFor(kind, a) {
  if (kind === "alert") return alertText(a);
  if (kind === "allClear") return allClearText(a);
  return drivingAgainText(a);
}

/** The phone number as a field key in `received` / `responders` (no "+"). */
function phoneKey(phone) {
  return String(phone || "").replace(/^\+/, "");
}

/**
 * Who gets this text (decided 23 Nov 2026: the app alert comes first, the
 * text is the backup). The alert goes only to members whose phone hasn't
 * shown the app alert (no entry in `received`); the follow-ups ("moving
 * again", all clear) go only to the members who got the alert by text.
 * Alerts from before this rule (no `smsTo`) keep texting everyone.
 */
function recipientsFor(kind, to, alert) {
  if (kind === "alert") {
    const received = new Set(Object.keys((alert && alert.received) || {}));
    return to.filter((p) => !received.has(phoneKey(p)));
  }
  if (alert && Array.isArray(alert.smsTo)) {
    const texted = new Set(alert.smsTo);
    return to.filter((p) => texted.has(p));
  }
  return to;
}

module.exports = {alertText, allClearText, drivingAgainText, whatToSend, textFor, recipientsFor, phoneKey};
