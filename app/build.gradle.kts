plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.kapt")
    id("com.google.dagger.hilt.android")
    id("com.google.gms.google-services")
}

android {
    namespace = "com.seifa"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.seifa"
        minSdk = 26
        targetSdk = 36
        versionCode = 19
        versionName = "0.3.7"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        debug {
            // Pilot builds (installed directly): Safety Circle texts go out
            // from the driver's phone, which works with signal only.
            buildConfigField("boolean", "SERVER_SMS", "false")
        }
        release {
            // Google Play builds: Play doesn't allow SEND_SMS here, so the
            // server (Firebase + Twilio) sends the texts instead.
            buildConfigField("boolean", "SERVER_SMS", "true")
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests {
            // Off by default: AGP doesn't package app resources (strings,
            // drawables, ...) for JVM unit tests otherwise, so any
            // Robolectric test touching a real R.string/R.drawable — like
            // DriveMonitoringWorkerTest building a notification — hits
            // Resources.NotFoundException even though the resource
            // genuinely exists. Every earlier Robolectric test happened
            // not to touch resources, so this gap stayed latent until now.
            isIncludeAndroidResources = true
        }

        // Attempting to fix "Failed to receive the UTP test results" on
        // connectedAndroidTest: every run so far has the instrumentation
        // itself pass 26/26 on-device (confirmed via logcat, 3 separate
        // runs), while Gradle's own UTP result-collection layer fails to
        // receive that result afterward. Orchestrator runs each test class
        // in its own Instrumentation invocation instead of one shared
        // process — worth trying since it changes how/when results get
        // reported back, though it's not a guaranteed fix for this
        // specific symptom (it's mainly a test-isolation feature, and our
        // failure isn't from cross-test state leakage). Requires the
        // androidx.test:orchestrator artifact below — without it, this
        // setting alone would just fail to find/install the orchestrator
        // APK instead.
        execution = "ANDROIDX_TEST_ORCHESTRATOR"

        // Real AGP option, but tied to snapshotting on test *failure* —
        // every run so far has 0 failures, so this shouldn't actually be
        // relevant to the specific flakiness we're chasing. Included
        // anyway since it's harmless and was explicitly requested.
        emulatorSnapshots {
            maxSnapshotsForTestFailures = 0
        }
    }

    kotlinOptions {
        jvmTarget = "17"
        // Firebase 33.16 (needed for current phone sign-in checks) is built with
        // Kotlin 2.1; this project is on Kotlin 1.9. Its Kotlin metadata is only
        // read for Kotlin-only extensions, which Seifa doesn't use.
        freeCompilerArgs += listOf("-Xskip-metadata-version-check")
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.14"
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    // Core / lifecycle
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.1")
    implementation("androidx.activity:activity-compose:1.9.0")

    // Compose
    implementation("androidx.compose.ui:ui:1.6.8")
    implementation("androidx.compose.ui:ui-tooling-preview:1.6.8")
    implementation("androidx.compose.material3:material3:1.2.1")
    debugImplementation("androidx.compose.ui:ui-tooling:1.6.8")

    // Hilt (DI) — kapt generates the component graph, no manual wiring.
    implementation("com.google.dagger:hilt-android:2.50")
    kapt("com.google.dagger:hilt-compiler:2.50")
    // Required for hiltViewModel() inside @Composable functions (not in the
    // original dependency list, but MainActivity's Hilt-injected ViewModel
    // needs it to compile).
    implementation("androidx.hilt:hilt-navigation-compose:1.2.0")

    // Location / motion signals used by the Phase 1 sensor collector.
    implementation("com.google.android.gms:play-services-location:21.1.0")
    implementation("com.google.android.gms:play-services-awareness:19.0.1")

    // Local persistence for buffered sensor readings.
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    kapt("androidx.room:room-compiler:2.6.1")

    // Firebase (BOM manages versions for the two modules below).
    implementation(platform("com.google.firebase:firebase-bom:33.16.0"))
    implementation("com.google.firebase:firebase-firestore-ktx")
    implementation("com.google.firebase:firebase-messaging-ktx")
    implementation("com.google.firebase:firebase-auth-ktx")
    // The server confirms the sign-in phone for the Safety Circle (confirmPhone).
    implementation("com.google.firebase:firebase-functions-ktx")

    // "Continue with Google" (Android Credential Manager + Sign in with Google).
    implementation("androidx.credentials:credentials:1.3.0")
    implementation("androidx.credentials:credentials-play-services-auth:1.3.0")
    implementation("com.google.android.libraries.identity.googleid:googleid:1.1.1")

    // FFT for engine-vibration analysis (AccelerometerAnalyzer). Not
    // actually present before this task despite being assumed already
    // added — commons-math3 is the current artifact (the old "commons-math"
    // 1.x/2.x coordinate is long dead).
    implementation("org.apache.commons:commons-math3:3.6.1")

    // WorkManager (Phase 2 background monitoring) + its Hilt integration.
    // Neither was present before this task despite being assumed already
    // wired up — @HiltWorker/HiltWorkerFactory come from androidx.hilt,
    // a separate artifact (and separate kapt compiler) from com.google.dagger.
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("androidx.hilt:hilt-work:1.2.0")
    kapt("androidx.hilt:hilt-compiler:1.2.0")

    // Test
    testImplementation("junit:junit:4.13.2")
    // EscalationManagerTest relies on kotlin.test.assertNotNull's smart-cast
    // contract (see that file's import comment) — pinned to the Kotlin
    // plugin version already used elsewhere in this module.
    testImplementation("org.jetbrains.kotlin:kotlin-test:1.9.24")
    // Not in the original dependency list, but MotionSensorCollectorTest
    // needs to mock SensorManager/Sensor/SensorEvent — there's no other way
    // to exercise sensor-callback code on the JVM without real hardware.
    testImplementation("org.mockito:mockito-core:5.12.0")
    testImplementation("org.mockito.kotlin:mockito-kotlin:5.4.0")
    // LocationTrackerTest calls the real Location.distanceBetween — a
    // genuine android.jar method, not something we can just Mockito-mock.
    // Plain JVM unit tests run against a stub android.jar whose method
    // bodies all throw ("not mocked"); Robolectric swaps in the real
    // framework jar so that call executes its actual Vincenty-formula math.
    testImplementation("org.robolectric:robolectric:4.17")
    // DriveDetectionEngineTest drives the engine's internal input-collector
    // coroutines deterministically (no real/virtual delay) via a test
    // dispatcher — needed to control exactly when each fake source's
    // latest value has propagated before calling tick().
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
    // DriveMonitoringWorkerTest builds the worker via TestListenableWorkerBuilder
    // rather than constructing it directly — the standard way to unit test a
    // CoroutineWorker without a real WorkManager runtime.
    testImplementation("androidx.work:work-testing:2.9.1")
    // ApplicationProvider.getApplicationContext(), needed to build the
    // worker above. androidx.test.ext:junit only pulls this in for the
    // androidTest source set, which is separate from testImplementation.
    testImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.5.1")
    // TripRepositoryTest (instrumented) uses runTest{} and kotlin.test
    // assertions — same gap as EscalationManagerTest hit in the JVM `test`
    // source set: androidTestImplementation is a separate configuration
    // from testImplementation, so adding those deps there didn't cover
    // this source set too.
    androidTestImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
    androidTestImplementation("org.jetbrains.kotlin:kotlin-test:1.9.24")
    // Required by testOptions.execution = "ANDROIDX_TEST_ORCHESTRATOR" above —
    // androidTestUtil (not androidTestImplementation) installs this as its
    // own separate APK alongside the test APK, which is how Orchestrator
    // actually runs.
    androidTestUtil("androidx.test:orchestrator:1.5.1")
}
