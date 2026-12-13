import com.android.build.api.dsl.ApkSigningConfig

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    jacoco
}

// The root build script reads the settings (-P or local.properties) and holds the SDK development key's signing.
@Suppress("UNCHECKED_CAST")
val prop = rootProject.extra["prop"] as (String) -> String?

@Suppress("UNCHECKED_CAST")
val takDebugKey = rootProject.extra["takDebugKey"] as (ApkSigningConfig) -> Boolean

// Developer ATAK, the SDK's atak.apk, is signed with the SDK's public development key: trusted in debug builds
// only (P9). The root build script holds its digest.
val developerAtak = rootProject.extra["sdkKeySha256"] as String

// Android audio, Bluetooth and the voice service, in the plugin APK's own process (plan §2.2).
android {
    namespace = "fi.opendefence.atak.voice.audio"
    compileSdk = 36
    defaultConfig {
        minSdk = 31 // B9: API 31's communication-device path, no legacy SCO or pre-31 Bluetooth permissions
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    // The instrumented test APK runs the service under the shipped APK's targetSdk, not minSdk (a library's default):
    // the foreground-service, while-in-use, audio-focus and receiver rules differ below it.
    testOptions {
        targetSdk =
            libs.versions.targetSdk
                .get()
                .toInt()
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // A library ships no APK: this signs only its instrumented test APK. With the four takDebugKey settings it is the
    // SDK development key, the debug pin, so the service tests attach as developer ATAK. Without them, or with
    // -PforeignTestSigner=true, it is the platform debug key, and the service refuses every call. The owner's device
    // run takes both passes (README); VoiceServiceTest runs the cases that fit the signer.
    if (prop("foreignTestSigner") != "true") takDebugKey(signingConfigs.getByName("debug"))
    // -PreleaseCandidateTest=true tests the release build type instead (connectedReleaseAndroidTest): its empty
    // ATAK_SIGNERS must refuse the SDK-signed test APK on every call (README, Device tests, run 5). The digest goes
    // to the test run as an instrumentation argument only, never into shipped code, so the run fails when the test
    // APK is not SDK-signed or when the release pins accept it.
    if (prop("releaseCandidateTest") == "true") {
        testBuildType = "release"
        defaultConfig.testInstrumentationRunnerArguments["sdkKeySha256"] = developerAtak
    }
    buildFeatures {
        aidl = true // the binder contract, IVoicePlant and IVoiceListener (plan §2.4)
        buildConfig = true
    }
    buildTypes {
        // ATAK_SIGNERS: the SHA-256 digests of the ATAK signing certificates whose UID may attach (plan §4.2, J2).
        // ATAK_PACKAGES: the packages one of which that UID must hold, so that another app signed with ATAK's key
        // (TPP is believed to sign partners' plugins with it) cannot attach from its own process.
        debug {
            enableUnitTestCoverage = true
            buildConfigField("String[]", "ATAK_SIGNERS", "{\"$developerAtak\"}")
            // And the instrumented test APK (namespace + ".test"), which attaches as developer ATAK in the service tests.
            buildConfigField("String[]", "ATAK_PACKAGES", "{\"com.atakmap.app.civ\", \"fi.opendefence.atak.voice.audio.test\"}")
        }
        release {
            // Play Store ATAK-CIV's one signer (O=ATAK Development Group, no rotation lineage), read with apksigner
            // from com.atakmap.app.civ 5.6.0.12 [playstore] on 2026-10-26. TAK.gov's ATAK-CIV 5.6.0.24, 5.7.0.17 and
            // 5.8.0.10 (read 2026-11-19) and 5.7.0.18, 5.8.0.12 and 5.9.0.4 (read 2026-12-13) carry the same signer,
            // with no lineage: check each new release (Q10, N5). Never the SDK key.
            buildConfigField(
                "String[]",
                "ATAK_SIGNERS",
                "{\"94cf4bac08acfd8a90ddfce88f5772215ae0639833d5dd8bfe3fd6819c8961da\"}", // pragma: allowlist secret
            )
            buildConfigField("String[]", "ATAK_PACKAGES", "{\"com.atakmap.app.civ\"}")
        }
    }
    // The JaCoCo that :core already uses: no second agent or report engine to verify.
    testCoverage { jacocoVersion = project.the<JacocoPluginExtension>().toolVersion }
    // The JVM stand-in for logcat that the unit tests of :audio and :app share.
    sourceSets["test"].kotlin.srcDir(rootProject.file("testing/src"))
    lint {
        warningsAsErrors = true
        abortOnError = true
    }
}

dependencies {
    // This process has no ATAK copies, so it bundles exactly ATAK's stdlib: the root guard's one exception (N13).
    implementation(libs.kotlin.stdlib)
    testImplementation(libs.kotlin.test.junit)
    // The instrumented test APK only: never on a runtime classpath of :audio or :app (B5, N16).
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
    // The one test-only exception to :audio not depending on :core (plan §2.2): the on-device TLS trust cases drive
    // :core's VoiceClient against its test fixtures (FakeMurmur, TestCa) on Conscrypt. Never on a runtime classpath.
    androidTestImplementation(testFixtures(project(":core")))
}

// The test APK only: the three BouncyCastle jars of :core's test fixtures each carry the same licence file.
androidComponents.onVariants { variant ->
    variant.androidTest
        ?.packaging
        ?.resources
        ?.excludes
        ?.add("META-INF/LICENSE.md")
}

// Coverage floors in whole percent, fail-closed: plan §8.4 aims at 65%, and N16 measures :audio first. They hold
// what the JVM tests measure. The Android shells run only on a device and count against them: VoiceService,
// PermissionRequestActivity, GatedStub, MediaCodecOpus, the AudioRecord and AudioTrack wrappers, the BLE PTT scanner
// and reader shells (their state machines, PttScan and GattPttLink, are JVM-tested), and each class's platform
// bindings (create). Open for the owner (N16).
val instructionFloor = 61
val branchFloor = 67

// The floors measure the Kotlin compiler's output, which is all of our code and nothing else: AGP's generated R
// and BuildConfig classes live elsewhere. No file is excluded.
val jacocoUnitTestCoverageVerification by tasks.registering(JacocoCoverageVerification::class) {
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    description = "Fails below the instruction and branch floors of :audio's debug unit tests."
    val unitTests = tasks.named<Test>("testDebugUnitTest")
    dependsOn(unitTests)
    executionData.setFrom(unitTests.map { it.the<JacocoTaskExtension>().destinationFile!! }) // where AGP's agent writes
    classDirectories.setFrom(layout.buildDirectory.dir("tmp/kotlin-classes/debug"))
    sourceDirectories.setFrom("src/main/kotlin")
    setOnlyIf { true } // no test run means 0% coverage, not a skipped check
    violationRules {
        rule {
            limit {
                counter = "INSTRUCTION"
                minimum = instructionFloor.toBigDecimal().movePointLeft(2)
            }
            limit {
                counter = "BRANCH"
                minimum = branchFloor.toBigDecimal().movePointLeft(2)
            }
        }
    }
}
tasks.named("check") { dependsOn(jacocoUnitTestCoverageVerification) }

// The APK process's whole surface (plan §4.5), checked by the root build script's check<Variant>ManifestSurface:
// the merged manifest exports exactly the voice service and the permission activity, requests exactly these
// permissions (never INTERNET), and declares no foreground-service type but microphone and connectedDevice (never phoneCall).
extra["surfaceExported"] =
    setOf(
        "fi.opendefence.atak.voice.audio.service.VoiceService",
        "fi.opendefence.atak.voice.audio.service.PermissionRequestActivity",
    )
extra["surfacePermissions"] =
    listOf(
        "RECORD_AUDIO",
        "MODIFY_AUDIO_SETTINGS",
        "FOREGROUND_SERVICE",
        "FOREGROUND_SERVICE_MICROPHONE",
        "BLUETOOTH_CONNECT",
        "BLUETOOTH_SCAN",
        "FOREGROUND_SERVICE_CONNECTED_DEVICE",
        "POST_NOTIFICATIONS",
    ).map { "android.permission.$it" }
        .toSet()
extra["surfaceServiceTypes"] = setOf("microphone", "connectedDevice")
extra["surfaceProcesses"] = emptyMap<String, String>() // every component in the APK's default process
