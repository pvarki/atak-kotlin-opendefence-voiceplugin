import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.dsl.ApkSigningConfig
import java.util.zip.ZipFile
import javax.inject.Inject

buildscript {
    // This block compiles on its own, without the imports or the script's other declarations.
    // Settings come from -P or the gitignored local.properties only, read by the root build script.
    @Suppress("UNCHECKED_CAST")
    val prop = project.rootProject.extensions.extraProperties["prop"] as (String) -> String?
    // takdev would otherwise add the Maven local repository, whose artifacts nobody can verify.
    // It reads both keys, from any property source.
    check(listOf("takrepo.requireMavenLocal", "requireMavenLocal").all { prop(it) == null && project.findProperty(it) == null }) {
        "takrepo.requireMavenLocal and requireMavenLocal must not be set"
    }
    val takrepo = prop("takrepo.url") // devkit mode: set only where the TAK repo is reachable
    repositories {
        if (takrepo != null) {
            exclusiveContent {
                // The TAK credential goes to one repo, for one group.
                forRepository {
                    maven(takrepo) {
                        credentials {
                            username = prop("takrepo.user")
                            password = prop("takrepo.password")
                        }
                    }
                }
                filter { includeGroup("com.atakmap.gradle") }
            }
            mavenCentral() // whatever takdev itself depends on; hash-verified
        }
    }
    dependencies {
        if (takrepo != null) {
            classpath("com.atakmap.gradle:atak-gradle-takdev:3.5.3") // exact pin, never a dynamic version
        } else {
            // Local mode: takdev.plugin, else sdk.path, else the SDK samples layout (two folders below the SDK).
            val jar =
                prop("takdev.plugin")?.let(::File)
                    ?: prop("sdk.path")?.let { File(it, "atak-gradle-takdev.jar") }
                    ?: rootDir.resolve("../../atak-gradle-takdev.jar").takeIf { it.isFile }
                    ?: error("Set sdk.path in local.properties, or build with -PsdkFree=true")
            val sha256 =
                java.security.MessageDigest
                    .getInstance("SHA-256")
                    .digest(jar.readBytes())
                    .joinToString("") { "%02x".format(it) }
            // This jar runs inside the build with full access: accept only takdev 3.5.3.
            val takdev353 = "50b05fd4fe7600042ab6e63a05bf688c955a300beb682bfeca973ec93cad0436" // pragma: allowlist secret
            check(sha256 == takdev353) { "$jar is not takdev 3.5.3" }
            classpath(files(jar))
        }
    }
}

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

// The root build script reads the settings and holds the SDK development key's signing.
@Suppress("UNCHECKED_CAST")
val prop = rootProject.extra["prop"] as (String) -> String?

@Suppress("UNCHECKED_CAST")
val takDebugKey = rootProject.extra["takDebugKey"] as (ApkSigningConfig) -> Boolean

val sdkKeySha256 = rootProject.extra["sdkKeySha256"] as String

val atakVersion = providers.gradleProperty("atakVersion").get()
val atakSdkVersion = providers.gradleProperty("atakSdkVersion").get()
check(atakSdkVersion.startsWith("$atakVersion.")) { "atakSdkVersion $atakSdkVersion is not an ATAK $atakVersion SDK" }
val pluginVersion = providers.gradleProperty("pluginVersion").get()
val devKit = prop("takrepo.url") != null

// The build settings takdev reads while it applies (the SDK's documented build interface).
extra["ATAK_VERSION"] = atakVersion
extra["isDevKitEnabled"] =
    object : groovy.lang.Closure<Boolean>(this) {
        fun doCall() = devKit
    }
extra["takrepoUrl"] = prop("takrepo.url").orEmpty()
extra["takrepoUser"] = prop("takrepo.user").orEmpty()
extra["takrepoPassword"] = prop("takrepo.password").orEmpty()
// Devkit mode (TPP): takdev takes the newest SDK in the TAK repo unless pinned. Pin the SDK this line is built
// against, so its artifacts keep the hashes dependency verification records.
extra["takrepo.devkit.version"] = atakSdkVersion
if (devKit) {
    // Every com.atakmap artifact comes from the TAK repo only, never Google or Central. Declared before takdev
    // applies, because takdev uses its own repositories while it applies.
    repositories {
        exclusiveContent {
            forRepository {
                maven(prop("takrepo.url")!!) {
                    name = "takrepoAtak"
                    credentials {
                        username = prop("takrepo.user")
                        password = prop("takrepo.password")
                    }
                }
            }
            filter { includeGroupByRegex("""com\.atakmap(\..+)?""") }
        }
    }
}
apply(plugin = "atak-takdev-plugin")

repositories {
    // takdev adds a project repository, which hides the settings repositories here.
    google()
    mavenCentral()
}

// Layout AAaaMMmmpp: ATAK major and minor, then the plugin's major, minor and patch, two digits each (a leading
// zero drops). ATAK 5.6 with 1.2.3 gives 506_010_203. The ATAK baseline leads, so moving to a newer ATAK always
// upgrades. The maximum stays below Android's 2_100_000_000.
fun versionCodeOf(
    plugin: String,
    atak: String,
): Int {
    val (major, minor, patch) = plugin.substringBefore('+').split('.').map(String::toInt)
    val (atakMajor, atakMinor) = atak.split('.').map(String::toInt)
    require(atakMajor in 1..20 && listOf(atakMinor, major, minor, patch).all { it in 0..99 }) {
        "$plugin for ATAK $atak does not fit the versionCode layout"
    }
    return (atakMajor * 100 + atakMinor) * 1_000_000 + major * 10_000 + minor * 100 + patch
}

android {
    namespace = "fi.opendefence.atak.voice"
    compileSdk = 36
    defaultConfig {
        minSdk = 31 // B9: :audio ships in this APK and needs API 31
        targetSdk =
            libs.versions.targetSdk
                .get()
                .toInt() // the catalog's: :audio's device tests use it too
        // From gradle.properties: TPP builds have no .git, so never takdev's git-based versions.
        versionName = pluginVersion
        versionCode = versionCodeOf(pluginVersion, atakVersion)
    }
    flavorDimensions += "application"
    productFlavors {
        create("civ") {
            dimension = "application"
            manifestPlaceholders["atakApiVersion"] = "com.atakmap.app@$atakVersion.CIV"
        }
    }
    // The SDK development key, trusted only by developer ATAK; nothing secret in the repo.
    if (!takDebugKey(signingConfigs.getByName("debug"))) {
        logger.warn("No takDebugKey* settings in local.properties: debug APKs get the Android debug key, which developer ATAK refuses")
    }
    buildFeatures { buildConfig = true }
    // The certificates that may sign this APK's voice service, as SHA-256 digests of the signing certificate:
    // the plugin binds the service only after checking its signer against these (plan §2.4, §11.7).
    val serviceSigners = "SERVICE_SIGNERS_SHA256"
    buildTypes {
        debug {
            matchingFallbacks += "sdk" // takdev's devkit variants; which mode TPP builds in is unproven (D7)
            // The ATAK SDK's development key, from the root build script: public, so trusted in debug builds only.
            buildConfigField("String[]", serviceSigners, "{\"$sdkKeySha256\"}")
        }
        release {
            // Unsigned: TAK.gov's TPP signs it. This pins Play Store ATAK-CIV's signer (com.atakmap.app.civ
            // 5.6.0.12, read with apksigner on 2026-10-26), assuming TPP signs our APK with that key; RUNBOOK step
            // 5's apksigner check confirms or corrects it (Q10, N5). A wrong pin fails closed: the release binds no
            // service.
            buildConfigField(
                "String[]",
                serviceSigners,
                "{\"94cf4bac08acfd8a90ddfce88f5772215ae0639833d5dd8bfe3fd6819c8961da\"}", // pragma: allowlist secret
            )
            isMinifyEnabled = true
            proguardFiles("proguard-rules.pro") // never proguard-android-optimize.txt
            matchingFallbacks += "odk"
            vcsInfo.include = false // TPP builds have no .git: the same bytes from a checkout or an archive
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging {
        jniLibs { useLegacyPackaging = true } // takdev's lint fails release builds without it
        // The protobuf lite runtime reads neither .proto sources nor descriptor sets: the generated classes are all.
        resources { excludes += listOf("**/*.proto", "**/*.proto.bin") }
    }
    bundle { storeArchive { enable = false } } // TAK's inner signing check needs it off
    // The JVM stand-in for logcat that the unit tests of :audio and :app share.
    sourceSets["test"].kotlin.srcDir(rootProject.file("testing/src"))
    lint {
        warningsAsErrors = true
    }
}

// The shipped APK's whole surface (plan §4.5), checked by the root build script's check<Variant>ManifestSurface:
// the discovery stub plus exactly what :audio merges in, the voice service and the permission activity, its eight
// permissions (never INTERNET) and the microphone and connectedDevice foreground-service types. Any other addition fails the check.
extra["surfaceExported"] =
    setOf(
        "com.atakmap.app.component",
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

// The discovery stub runs in its own process (P5): a launch of the missing class crashes there, never where the
// service and the permission activity run. Every other component stays in the default process.
extra["surfaceProcesses"] = mapOf("com.atakmap.app.component" to ":atakstub")

// LICENSE, NOTICE and the licence texts that the bundled code requires, shipped in the APK as assets/licenses/
// (plan §3.4).
abstract class LicenceAssets : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val licences: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @get:Inject
    abstract val fs: FileSystemOperations

    @TaskAction
    fun copy() {
        fs.sync {
            from(licences)
            into(outputDir.dir("licenses"))
        }
    }
}

// The names that check<Variant>ApkContents requires, fixed here and not read from licenceAssets: dropping a text from
// either list fails the check.
val requiredLicences =
    setOf(
        "LICENSE",
        "LICENSE-Apache-2.0.txt",
        "NOTICE",
        "LICENSE-Mumble.txt",
        "LICENSE-protobuf.txt",
        "LICENSE-threetenbp.txt",
    )

val licenceAssets =
    tasks.register<LicenceAssets>("licenceAssets") {
        licences.from(
            rootProject.file("LICENSE"),
            rootProject.file("LICENSE-Apache-2.0.txt"),
            rootProject.file("NOTICE"),
            project(":core").file("src/main/proto/LICENSE-Mumble.txt"),
            project(":core").file("LICENSE-protobuf.txt"),
            file("LICENSE-threetenbp.txt"),
        )
    }
androidComponents.onVariants { variant ->
    variant.sources.assets?.addGeneratedSourceDirectory(licenceAssets, LicenceAssets::outputDir)
    // The built APK carries every licence text and no protobuf schema.
    val apkDir = variant.artifacts.get(SingleArtifact.APK)
    val apkLoader = variant.artifacts.getBuiltArtifactsLoader()
    val checkApk =
        tasks.register("check${variant.name.replaceFirstChar { it.uppercase() }}ApkContents") {
            group = LifecycleBasePlugin.VERIFICATION_GROUP
            description = "Checks the APK for the licence texts and for protobuf schemas."
            inputs.dir(apkDir)
            inputs.property("requiredLicences", requiredLicences)
            doLast {
                val apk =
                    apkLoader
                        .load(apkDir.get())!!
                        .elements
                        .single()
                        .outputFile
                val names = ZipFile(apk).use { zip -> zip.entries().toList().map { it.name } }
                val bundled =
                    licenceAssets
                        .get()
                        .licences
                        .map { it.name }
                        .toSet()
                check(bundled == requiredLicences) { "licenceAssets bundles $bundled, not $requiredLicences" }
                val missing = requiredLicences.map { "assets/licenses/$it" } - names.toSet()
                check(missing.isEmpty()) { "$apk lacks $missing" }
                val schemas = names.filter { it.endsWith(".proto") || it.endsWith(".proto.bin") }
                check(schemas.isEmpty()) { "$apk carries $schemas" }
            }
        }
    tasks.named("check") { dependsOn(checkApk) }
}

dependencies {
    implementation(project(":core"))
    // The voice service ships in this APK. app/ reaches it only through <pkg>.audio.ipc (single-audio-owner).
    // Its kotlin-stdlib ships with it; the JetBrains annotations have no runtime use and stay out.
    implementation(project(":audio")) { exclude(group = "org.jetbrains", module = "annotations") }
    compileOnly(libs.kotlin.stdlib) // ATAK provides it; takdev adds ATAK's main.jar compileOnly
    testImplementation(libs.kotlin.test.junit)
    testImplementation(testFixtures(project(":core"))) // the in-memory test CA; bcpkix stays test-only (B5)
}
