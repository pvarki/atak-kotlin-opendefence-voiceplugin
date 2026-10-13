plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    jacoco
}

// Developer ATAK, the SDK's atak.apk (apksigner verify --print-certs), is signed with the SDK's public development
// key: trusted in debug builds only (P9).
val developerAtak = "ccb0994def1e512877a02bf84ef1099ebae3d156dd78e638b77f5c31c9ac7234" // pragma: allowlist secret

// Android audio, Bluetooth and the voice service, in the plugin APK's own process (plan §2.2).
android {
    namespace = "fi.opendefence.atak.voice.audio"
    compileSdk = 36
    defaultConfig {
        minSdk = 31 // B9: API 31's communication-device path, no legacy SCO or pre-31 Bluetooth permissions
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        aidl = true // the binder contract, IVoicePlant and IVoiceListener (plan §2.4)
        buildConfig = true
    }
    buildTypes {
        // ATAK_SIGNERS: the SHA-256 digests of the ATAK signing certificates whose UID may attach (plan §4.2, J2).
        debug {
            enableUnitTestCoverage = true
            buildConfigField("String[]", "ATAK_SIGNERS", "{\"$developerAtak\"}")
        }
        release {
            // Play and TPP ATAK's signers are not known yet (Q10, N5): none, so a release build refuses every caller.
            buildConfigField("String[]", "ATAK_SIGNERS", "{}")
        }
    }
    // The JaCoCo that :core already uses: no second agent or report engine to verify.
    testCoverage { jacocoVersion = project.the<JacocoPluginExtension>().toolVersion }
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
}

// Coverage floors in whole percent, fail-closed: plan §8.4 aims at 65%, and N16 measures :audio first. They hold
// what the JVM tests measure. The Android shells run only on a device and count against them: VoiceService,
// GatedStub, MediaCodecOpus, the AudioRecord and AudioTrack wrappers and each class's platform bindings (create).
// Open for the owner (N16).
val instructionFloor = 62
val branchFloor = 69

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
// the merged manifest exports exactly the voice service, requests exactly these permissions (never INTERNET), and
// declares no foreground-service type but microphone (never phoneCall).
extra["surfaceExported"] = setOf("fi.opendefence.atak.voice.audio.service.VoiceService")
extra["surfacePermissions"] =
    listOf(
        "RECORD_AUDIO",
        "MODIFY_AUDIO_SETTINGS",
        "FOREGROUND_SERVICE",
        "FOREGROUND_SERVICE_MICROPHONE",
        "BLUETOOTH_CONNECT",
        "POST_NOTIFICATIONS",
    ).map { "android.permission.$it" }
        .toSet()
extra["surfaceServiceTypes"] = setOf("microphone")
