/**
 * Seifa Safety Circle push notifications.
 *
 * When a driver's Safety Circle alert starts, every circle member who has
 * the Seifa app (signed in with the invited number) gets a high-priority
 * push, so their phone rings even if Seifa is closed. When the alert ends
 * they get the all-clear. The app alert comes first; texts (circleAlertSms,
 * below) are the backup for members whose phone didn't show it.
 */
const {onDocumentWritten} = require("firebase-functions/v2/firestore");
const {logger} = require("firebase-functions");
const {initializeApp} = require("firebase-admin/app");
const {getFirestore, FieldValue} = require("firebase-admin/firestore");
const {getMessaging} = require("firebase-admin/messaging");

initializeApp();

// Must match the Firestore database location (Tel Aviv).
const REGION = "me-west1";

exports.circleAlertPush = onDocumentWritten({document: "alerts/{alertId}", region: REGION}, async (event) => {
  const before = event.data.before.exists ? event.data.before.data() : null;
  const after = event.data.after.exists ? event.data.after.data() : null;
  if (!after) return;

  const becameActive = after.status === "active" && (!before || before.status !== "active");
  const becameResolved = after.status === "resolved" && before && before.status === "active";
  if (!becameActive && !becameResolved) return;

  const phones = (after.memberPhones || []).filter(Boolean).slice(0, 30);
  if (phones.length === 0) return;

  const db = getFirestore();
  const users = await db.collection("users").where("phone", "in", phones).get();
  const tokens = [];
  const ownerOf = {};
  users.forEach((doc) => {
    if (doc.id === after.ownerUid) return;
    (doc.get("fcmTokens") || []).forEach((t) => {
      if (!ownerOf[t]) {
        tokens.push(t);
        ownerOf[t] = doc.ref;
      }
    });
  });
  if (tokens.length === 0) {
    logger.info("No members with the app", {alertId: event.params.alertId});
    return;
  }

  const car = after.car || {};
  const data = {
    type: becameActive ? "alert" : "clear",
    alertId: event.params.alertId,
    ownerName: String(after.ownerName || ""),
    ownerPhone: String(after.ownerPhone || ""),
    stoppedAtMs: String(after.stoppedAtMs || 0),
    alertedAtMs: String(after.alertedAtMs || 0),
    test: String(after.test === true),
    lat: car.lat != null ? String(car.lat) : "",
    lng: car.lng != null ? String(car.lng) : "",
  };

  const res = await getMessaging().sendEachForMulticast({
    tokens,
    data,
    android: {priority: "high", ttl: 60 * 60 * 1000},
  });
  logger.info("Sent", {alertId: event.params.alertId, type: data.type, ok: res.successCount, failed: res.failureCount});

  // Forget tokens of uninstalled apps.
  const stale = [];
  res.responses.forEach((r, i) => {
    const code = r.error && r.error.code;
    if (code === "messaging/registration-token-not-registered" || code === "messaging/invalid-registration-token") {
      stale.push(tokens[i]);
    }
  });
  await Promise.all(stale.map((t) => ownerOf[t].update({fcmTokens: FieldValue.arrayRemove(t)})));
});

// ==================== Safety Circle text messages (Google Play builds) ====================
//
// Google Play doesn't let Seifa send SMS from the driver's phone, so Play
// builds mark their alerts `serverSms: true` and this function texts the
// circle through Twilio. Pilot builds (installed directly) still text from
// the phone and never set the flag, so nobody gets the same text twice.
//
// Set the Twilio keys once (they never go in the code or in chat):
//   firebase functions:secrets:set TWILIO_ACCOUNT_SID
//   firebase functions:secrets:set TWILIO_AUTH_TOKEN
//   firebase functions:secrets:set TWILIO_FROM   (a Messaging Service SID "MG..." or a Twilio number)

const {defineSecret} = require("firebase-functions/params");
const sms = require("./smsText");

const TWILIO_ACCOUNT_SID = defineSecret("TWILIO_ACCOUNT_SID");
const TWILIO_AUTH_TOKEN = defineSecret("TWILIO_AUTH_TOKEN");
const TWILIO_FROM = defineSecret("TWILIO_FROM");

/** Same as the app's MAX_SAFETY_CONTACTS. */
const MAX_RECIPIENTS = 4;
/**
 * DECIDED 23 Nov 2026: the app alert first, the text as backup. Wait this
 * long after the alert starts, then text only the members whose phone
 * hasn't shown it (see sms.recipientsFor). Same as SeifaRules
 * circle.serverBackupTextWaitSeconds.
 */
const BACKUP_TEXT_WAIT_SECONDS = 30;
/** Abuse guard: at most this many texts per driver per day. */
const MAX_TEXTS_PER_DAY = 60;

exports.circleAlertSms = onDocumentWritten(
  {document: "alerts/{alertId}", region: REGION, timeoutSeconds: 120, secrets: [TWILIO_ACCOUNT_SID, TWILIO_AUTH_TOKEN, TWILIO_FROM]},
  async (event) => {
    const before = event.data.before.exists ? event.data.before.data() : null;
    const after = event.data.after.exists ? event.data.after.data() : null;
    const kind = sms.whatToSend(before, after);
    if (!kind) return;

    const db = getFirestore();
    const alertRef = event.data.after.ref;
    const alertId = event.params.alertId;

    // Only numbers that are in the driver's own Safety Circle, at most 4.
    const circle = await db.collection("circles").doc(after.ownerUid).get();
    const circlePhones = new Set((circle.exists && circle.get("memberPhones")) || []);
    const to = [...new Set(after.memberPhones || [])]
      .filter((p) => typeof p === "string" && /^\+\d{8,15}$/.test(p) && circlePhones.has(p))
      .slice(0, MAX_RECIPIENTS);
    if (to.length === 0) {
      logger.warn("No circle numbers to text", {alertId, kind});
      return;
    }

    // Claim this text exactly once (retries and re-writes don't resend),
    // and count it against the driver's daily limit.
    const day = new Date().toISOString().slice(0, 10);
    const userRef = db.collection("users").doc(after.ownerUid);
    const claimed = await db.runTransaction(async (tx) => {
      const [a, u] = await Promise.all([tx.get(alertRef), tx.get(userRef)]);
      if (a.get(`smsSent.${kind}`)) return false;
      const used = u.get("smsDay") === day ? (u.get("smsCount") || 0) : 0;
      if (used + to.length > MAX_TEXTS_PER_DAY) return "limit";
      tx.set(alertRef, {smsSent: {[kind]: Date.now()}}, {merge: true});
      tx.set(userRef, {smsDay: day, smsCount: used + to.length}, {merge: true});
      return true;
    });
    if (claimed === "limit") {
      logger.error("Daily text limit reached", {alertId, owner: after.ownerUid});
      await alertRef.set({sms: {[kind]: {error: "daily_limit"}}}, {merge: true});
      return;
    }
    if (!claimed) return;

    // The app alert goes first: give members' phones time to show it, then
    // text only those whose phone didn't (or who don't have the app).
    let latest = after;
    if (kind === "alert") {
      await new Promise((r) => setTimeout(r, BACKUP_TEXT_WAIT_SECONDS * 1000));
      const now = await alertRef.get();
      latest = now.exists ? now.data() : after;
      if (latest.status !== "active") {
        logger.info("Resolved before the backup text was needed", {alertId});
        await alertRef.set({smsTo: []}, {merge: true});
        return;
      }
    }
    const recipients = sms.recipientsFor(kind, to, latest);
    if (kind === "alert") await alertRef.set({smsTo: recipients}, {merge: true});
    if (recipients.length === 0) {
      logger.info("No backup texts needed", {alertId, kind, members: to.length});
      return;
    }

    const body = sms.textFor(kind, after);
    const results = await Promise.all(recipients.map((phone) => sendTwilio(phone, body)));
    const sent = results.filter((r) => r.ok).length;
    logger.info("Circle texts", {alertId, kind, sent, failed: recipients.length - sent, appReached: to.length - recipients.length});
    await alertRef.set({
      sms: {[kind]: {at: Date.now(), sent, failed: recipients.length - sent, errors: results.filter((r) => !r.ok).map((r) => r.error)}},
    }, {merge: true});
  },
);

async function sendTwilio(to, body) {
  const sid = TWILIO_ACCOUNT_SID.value();
  const from = TWILIO_FROM.value();
  const params = new URLSearchParams({To: to, Body: body});
  if (from.startsWith("MG")) params.set("MessagingServiceSid", from);
  else params.set("From", from);
  try {
    const res = await fetch(`https://api.twilio.com/2010-04-01/Accounts/${sid}/Messages.json`, {
      method: "POST",
      headers: {
        "Authorization": "Basic " + Buffer.from(`${sid}:${TWILIO_AUTH_TOKEN.value()}`).toString("base64"),
        "Content-Type": "application/x-www-form-urlencoded",
      },
      body: params,
    });
    if (res.ok) return {ok: true};
    const err = await res.json().catch(() => ({}));
    return {ok: false, error: `${res.status} ${err.code || ""} ${err.message || ""}`.trim()};
  } catch (e) {
    return {ok: false, error: String(e && e.message || e)};
  }
}

// ==================== Delete account ====================
//
// Settings → Delete account writes deletionRequests/{uid}. This erases
// everything Seifa keeps online about that person, then their sign-in.

const {onDocumentCreated} = require("firebase-functions/v2/firestore");
const {getAuth} = require("firebase-admin/auth");

exports.deleteAccount = onDocumentCreated({document: "deletionRequests/{uid}", region: REGION}, async (event) => {
  const uid = event.params.uid;
  const db = getFirestore();
  let phone = event.data && event.data.get("phone");
  if (!phone) phone = await accountPhone(uid);

  // Their alerts, with the notes under each.
  const alerts = await db.collection("alerts").where("ownerUid", "==", uid).get();
  for (const doc of alerts.docs) await db.recursiveDelete(doc.ref);

  // Their own circle and profile.
  await db.recursiveDelete(db.collection("circles").doc(uid));
  await db.recursiveDelete(db.collection("users").doc(uid));

  // Their place in other people's circles.
  const joined = await db.collection("circles").where("memberUids", "array-contains", uid).get();
  await Promise.all(joined.docs.map((doc) => {
    const update = {memberUids: FieldValue.arrayRemove(uid)};
    if (phone) update[`joined.${String(phone).replace(/^\+/, "")}`] = FieldValue.delete();
    return doc.ref.update(update);
  }));

  try {
    await getAuth().deleteUser(uid);
  } catch (e) {
    if (e.code !== "auth/user-not-found") throw e;
  }
  await event.data.ref.delete();
  logger.info("Account deleted", {alerts: alerts.size, circlesLeft: joined.size});
});

// ==================== Sign-in: confirm the phone ====================
//
// People sign in with Google or an email and password, then a code texted
// to their phone (the second step). The Safety Circle knows them by that
// phone, so once it's added the app calls confirmPhone: it copies the
// phone into the `seifa_phone` claim, which the database rules check
// (firestore.rules, myPhone). Only this server can set it, and only from
// a phone confirmed by a texted code.
//
// Anything saved under an old phone-only sign-in (before 0.3.1) with the
// same number moves to the new account: the driver's own circle, their
// profile and their place in other people's circles.

const {onCall, HttpsError} = require("firebase-functions/v2/https");

/** The phone confirmed for sign-in: the second-step phone, else an old phone-only sign-in's. */
function confirmedPhoneOf(user) {
  const factors = (user.multiFactor && user.multiFactor.enrolledFactors) || [];
  const factor = factors.find((f) => f.factorId === "phone" && f.phoneNumber);
  return factor ? factor.phoneNumber : (user.phoneNumber || null);
}

async function accountPhone(uid) {
  try {
    const user = await getAuth().getUser(uid);
    return (user.customClaims && user.customClaims.seifa_phone) || confirmedPhoneOf(user);
  } catch (e) {
    return null;
  }
}

exports.confirmPhone = onCall({region: REGION}, async (request) => {
  const uid = request.auth && request.auth.uid;
  if (!uid) throw new HttpsError("unauthenticated", "Sign in first.");
  const auth = getAuth();
  const user = await auth.getUser(uid);
  const factors = (user.multiFactor && user.multiFactor.enrolledFactors) || [];
  const factor = factors.find((f) => f.factorId === "phone" && f.phoneNumber);
  if (!factor) throw new HttpsError("failed-precondition", "Add a phone first.");
  const phone = factor.phoneNumber;

  await moveOldPhoneSignIn(uid, phone);

  const claims = user.customClaims || {};
  if (claims.seifa_phone !== phone) {
    await auth.setCustomUserClaims(uid, {...claims, seifa_phone: phone});
  }
  logger.info("Phone confirmed for the Safety Circle");
  return {phone};
});

// Adding the phone (second step) needs a confirmed email on the account.
// Google confirms its accounts' emails, but with "Create multiple accounts
// for each identity provider" (Firebase → Authentication → Settings) a
// Google sign-in gets no account email at all: it's only on the Google
// entry (found 23 Nov 2026). The app calls this before adding the phone:
// for an account signed in with Google, it sets the account's email to the
// Google account's own and marks it confirmed.
exports.trustGoogleEmail = onCall({region: REGION}, async (request) => {
  const uid = request.auth && request.auth.uid;
  if (!uid) throw new HttpsError("unauthenticated", "Sign in first.");
  const auth = getAuth();
  const user = await auth.getUser(uid);
  if (user.email && user.emailVerified) return {emailVerified: true};
  const providers = user.providerData || [];
  const google = providers.find((p) => p.providerId === "google.com");
  const email = (user.email || "").toLowerCase();
  const googleEmail = ((google && google.email) || "").toLowerCase();
  const onlyGoogle = providers.length > 0 && providers.every((p) => p.providerId === "google.com");
  let update = null;
  if (google && googleEmail && (!email || email === googleEmail)) {
    // The account's email is (or becomes) the Google account's own.
    update = {email: google.email, emailVerified: true};
  } else if (google && !googleEmail && email && onlyGoogle) {
    // Signed in only with Google, so the account's email came from Google.
    update = {emailVerified: true};
  }
  if (!update) {
    logger.warn("Google email not trusted", {
      hasGoogle: !!google, hasEmail: !!email, hasGoogleEmail: !!googleEmail, onlyGoogle,
      providers: providers.map((p) => p.providerId),
    });
    throw new HttpsError("failed-precondition", "Not a Google account.");
  }
  try {
    await auth.updateUser(uid, update);
  } catch (e) {
    logger.error("Couldn't set the Google email", {code: e.code});
    if (e.code === "auth/email-already-exists") {
      throw new HttpsError("already-exists", "Another Seifa account uses this email.");
    }
    throw e;
  }
  logger.info("Google email set and confirmed", {setEmail: !!update.email});
  return {emailVerified: true};
});

/** Moves what an old phone-only sign-in with [phone] saved to the account [uid], then removes it. */
async function moveOldPhoneSignIn(uid, phone) {
  const auth = getAuth();
  let old;
  try {
    old = await auth.getUserByPhoneNumber(phone);
  } catch (e) {
    if (e.code === "auth/user-not-found") return;
    throw e;
  }
  if (!old || old.uid === uid) return;
  // Only a sign-in that was phone only. Anything else is someone's real account.
  if ((old.providerData || []).some((p) => p.providerId !== "phone")) return;

  const db = getFirestore();
  const oldUid = old.uid;

  // The driver's own circle: who's in it, and who already joined.
  const oldCircle = await db.collection("circles").doc(oldUid).get();
  if (oldCircle.exists) {
    const newRef = db.collection("circles").doc(uid);
    const current = await newRef.get();
    const moved = {...oldCircle.data(), ownerUid: uid, movedFromOldSignIn: true};
    // Keep anything the new account already saved; fill in the rest.
    await newRef.set(current.exists ? {...moved, ...current.data()} : moved);
    await db.recursiveDelete(oldCircle.ref);
  }

  // Their profile (name, language). Push tokens come from the new sign-in.
  const oldUser = await db.collection("users").doc(oldUid).get();
  if (oldUser.exists) {
    const rest = {...oldUser.data()};
    delete rest.fcmTokens;
    const newRef = db.collection("users").doc(uid);
    const current = await newRef.get();
    await newRef.set(current.exists ? {...rest, ...current.data()} : rest);
    await db.recursiveDelete(oldUser.ref);
  }

  // Their place in other people's circles.
  const key = phone.replace(/^\+/, "");
  const joined = await db.collection("circles").where("memberUids", "array-contains", oldUid).get();
  for (const doc of joined.docs) {
    await doc.ref.update({memberUids: FieldValue.arrayRemove(oldUid)});
    const update = {memberUids: FieldValue.arrayUnion(uid)};
    if (doc.get(`joined.${key}`)) update[`joined.${key}.uid`] = uid;
    await doc.ref.update(update);
  }

  // Past alerts stay as they are (history). The old sign-in goes, so the
  // number can't be used to sign in without the new first step.
  await auth.deleteUser(oldUid);
  logger.info("Moved an old phone-only sign-in to the new account", {circlesIn: joined.size, hadCircle: oldCircle.exists});
}
