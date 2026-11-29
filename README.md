# Seifa

Android app (Kotlin, Jetpack Compose, Firebase) that notices when a driver
parks and walks away without confirming everyone got out of the car, and
escalates to the driver and then to their Safety Circle.

## Building

1. Open the project in Android Studio and build (`./gradlew :app:assembleDebug`).
2. Unit tests: `./gradlew :app:testDebugUnitTest`.

### Antivirus that inspects HTTPS (Avast and similar)

If dependency downloads fail with `PKIX path building failed`, Java doesn't
trust the antivirus's certificate. Build a trust store with Java's usual list
plus the antivirus root certificate, keep it outside the project (for example
`~/.gradle/certs/truststore.jks`), and point Gradle at it in your **personal**
`~/.gradle/gradle.properties` — never in the project's `gradle.properties`:

```
org.gradle.jvmargs=-Xmx2048m -Dfile.encoding=UTF-8 -Djavax.net.ssl.trustStore=<path>/truststore.jks -Djavax.net.ssl.trustStorePassword=changeit
systemProp.javax.net.ssl.trustStore=<path>/truststore.jks
systemProp.javax.net.ssl.trustStorePassword=changeit
```

## Firebase

`app/google-services.json` (the Firebase app config) is not included in this
public copy; add your own from the Firebase console to build. Cloud Functions and Firestore rules are in
`functions/` and `firestore.rules` (deploy with the Firebase CLI).

## Secrets

No secret belongs in this repository. Before anyone outside the pilot
installs the app: remove the Firebase test phone numbers in the Firebase
console, and move the WhatsApp (Meta) token to a Cloud Function.
