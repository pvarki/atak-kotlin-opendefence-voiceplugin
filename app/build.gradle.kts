import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.dsl.ApkSigningConfig
import java.util.zip.ZipFile
import javax.inject.Inject

buildscript {
    // This block compiles on its own, without the imports or the script's other declarations.
    // Settings come from any Gradle property source or the gitignored local.properties, read by the root build script.
    // TPP's build host writes its own into gradle.properties (gradle-properties-build-host keeps them out of git).
    @Suppress("UNCHECKED_CAST")
    val prop = project.rootProject.extensions.extraProperties["prop"] as (String) -> String?
    val local = project.rootProject.extensions.extraProperties["localProperties"] as java.util.Properties
    // takdev would otherwise add the Maven local repository, whose artifacts nobody can verify.
    // It reads both keys, from any property source.
    check(listOf("takrepo.requireMavenLocal", "requireMavenLocal").all { prop(it) == null && project.findProperty(it) == null }) {
        "takrepo.requireMavenLocal and requireMavenLocal must not be set"
    }
    // One build per ATAK line (major.minor), chosen by atakVersion. Each line builds against one SDK release: devkit
    // mode fetches it by version, and a local SDK must have its main.jar. Its takdev is pinned by version for devkit
    // mode and by sha256 for the SDK's jar, because takdev runs inside the build with full access.
    val atakVersion = project.providers.gradleProperty("atakVersion").get()
    val line = atakVersion.split('.').take(2).joinToString(".")
    // The line table, gradle/atak-lines.txt: line, SDK release, its main.jar's sha256, its takdev version, and its
    // atak-gradle-takdev.jar's sha256. checkAtakLines checks the file's form.
    val (sdkVersion, mainJarSha256, takdevVersion, takdevSha256) =
        rootDir
            .resolve("gradle/atak-lines.txt")
            .readLines()
            .map { it.substringBefore('#').trim() }
            .filter { it.isNotEmpty() }
            .map { row -> row.split(' ', '\t').filter(String::isNotEmpty) }
            .firstOrNull { it.first() == line }
            ?.drop(1)
            ?: error("atakVersion $atakVersion: ATAK $line is not in gradle/atak-lines.txt")
    check(sdkVersion.startsWith("$atakVersion.")) { "atakVersion $atakVersion is not that of ATAK $line's SDK, $sdkVersion" }
    val takrepo = prop("takrepo.url") // devkit mode: set only where the TAK repo is reachable
    repositories {
        if (takrepo != null) {
            // The TAK credential goes to one repo, for one group, and Central never serves that group. Filters on these
            // repositories only, never exclusiveContent: that edits every repository added later, and TPP's init script
            // adds back its own after the build has used it, which Gradle refuses.
            maven(takrepo) {
                credentials {
                    username = prop("takrepo.user")
                    password = prop("takrepo.password")
                }
                content { includeGroup("com.atakmap.gradle") }
            }
            mavenCentral { content { excludeGroupByRegex("""com\.atakmap(\..+)?""") } } // whatever takdev depends on
        }
    }
    dependencies {
        if (takrepo != null) {
            project.logger.lifecycle("ATAK SDK $atakVersion.x: devkit mode, from ${java.net.URI(takrepo).host}")
            classpath("com.atakmap.gradle:atak-gradle-takdev:$takdevVersion") // exact pin, never a dynamic version
        } else {
            fun sha256(file: File): String? {
                if (!file.isFile) return null
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                java.security.DigestInputStream(file.inputStream(), digest).use { it.transferTo(java.io.OutputStream.nullOutputStream()) }
                return digest.digest().joinToString("") { "%02x".format(it) }
            }
            // Local mode: one SDK folder, the line's, gives both takdev and main.jar. A Gradle property sdk.path, else
            // sdk.path.<line> (a checkout that builds every line), else sdk.path, else the SDK samples layout (two
            // folders up).
            val named =
                project.findProperty("sdk.path")?.toString()
                    ?: local.getProperty("sdk.path.$line")
                    ?: local.getProperty("sdk.path")
            val samples = rootDir.resolve("../..").canonicalFile
            val sdk =
                named?.let { File(it).canonicalFile }
                    ?: samples.takeIf { it.resolve("main.jar").isFile }
                    ?: error("Set sdk.path.$line or sdk.path in local.properties, or build with -PsdkFree=true")
            // takdev reads local.properties' sdk.path before any other setting, and takes main.jar from an ATAK source
            // tree or the samples layout before any sdk.path: refuse each one that is not this SDK.
            check(local.getProperty("sdk.path")?.let { File(it).canonicalFile } in listOf(null, sdk)) {
                "local.properties' sdk.path, which takdev reads first, is not $sdk: name each line's SDK as sdk.path.<major.minor>"
            }
            check(!samples.resolve("ATAK/app/build/libs/main.jar").exists()) {
                "takdev would compile against $samples/ATAK/app/build/libs/main.jar: build outside an ATAK source tree"
            }
            check(samples == sdk || !samples.resolve("main.jar").exists()) {
                "takdev would compile against $samples/main.jar, not $sdk's: build ATAK $line from a checkout outside that SDK"
            }
            check(prop("takdev.plugin") == null) { "takdev.plugin is not read: the build takes takdev from the line's SDK" }
            // The line table names the SDK release whose main.jar and takdev were reviewed. Another patch release of the
            // same line builds too, with a warning that names its hashes. An SDK of another line still fails, and so
            // does a takdev of another version.
            val mainJar = sha256(sdk.resolve("main.jar")) ?: error("$sdk has no main.jar")
            val found =
                if (mainJar == mainJarSha256) {
                    sdkVersion
                } else {
                    val release = Regex("""^\+ ATAK CIV (\d+(\.\d+){3}) SDK\b""")
                    sdk
                        .resolve("CHANGELOG.txt")
                        .takeIf { it.isFile }
                        ?.useLines { lines -> lines.firstNotNullOfOrNull { release.find(it)?.groupValues?.get(1) } }
                        ?: error("$sdk is not the ATAK $sdkVersion SDK, and its CHANGELOG.txt names no SDK release")
                }
            check(found.startsWith("$atakVersion.")) { "$sdk is the ATAK $found SDK, not an ATAK $atakVersion one" }
            val jar = sdk.resolve("atak-gradle-takdev.jar")
            val takdev = sha256(jar) ?: error("$sdk has no atak-gradle-takdev.jar")
            if (takdev != takdevSha256) {
                val shipped =
                    java.util.jar
                        .JarFile(jar)
                        .use { it.manifest?.mainAttributes?.getValue("takdevVersion") }
                check(shipped == takdevVersion) { "$jar is takdev $shipped, not takdev $takdevVersion, which ATAK $line builds with" }
            }
            if (mainJar != mainJarSha256 || takdev != takdevSha256) {
                project.logger.warn(
                    "ATAK SDK $found in $sdk is not the reviewed release, $sdkVersion: main.jar sha256 $mainJar, " +
                        "atak-gradle-takdev.jar sha256 $takdev. Check that this SDK is TAK.gov's; the deny rules and the " +
                        "surface locks were reviewed against $sdkVersion.",
                )
            }
            project.extensions.extraProperties["sdk.path"] = sdk.path
            project.logger.lifecycle("ATAK SDK $found: local, $sdk")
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
// Devkit mode: no takrepo.devkit.version, as in the SDK's samples. takdev takes the newest patch release of atakVersion
// on the TAK repo: that repo has not had the local SDK's exact release (TPP, 2026-10-26).
// Every com.atakmap artifact comes from the TAK repo, never Google or Central (their filters below). Declared before
// takdev applies, because takdev uses its own repositories while it applies. Filters, not exclusiveContent (buildscript
// block above).
if (devKit) {
    repositories {
        maven(prop("takrepo.url")!!) {
            name = "takrepoAtak"
            credentials {
                username = prop("takrepo.user")
                password = prop("takrepo.password")
            }
            content { includeGroupByRegex("""com\.atakmap(\..+)?""") }
        }
    }
}
apply(plugin = "atak-takdev-plugin")
// takdev 3.6.0 and 3.7.0 (the ATAK 5.6 to 5.9 lines) run installRequiredNdk before every build: on CI, for a build
// file that names an ndkVersion, it starts the Android SDK's sdkmanager, which downloads outside dependency
// verification. Voice has no native code and needs no NDK.
tasks.matching { it.name == "installRequiredNdk" }.configureEach { enabled = false }
// Devkit mode: takdev logs only "Failed to resolve remote" when the SDK does not resolve, and not which version it took.
// Resolve atakVersion's patch releases as takdev does and name the version found or each failure's causes; Gradle's
// messages carry no credentials.
if (devKit) {
    val sdk = "[$atakVersion,${atakVersion.substringBeforeLast('.')}.${atakVersion.substringAfterLast('.').toInt() + 1})"

    fun causes(t: Throwable) = generateSequence(t) { it.cause }.joinToString(" <- ") { it.message?.lineSequence()?.first() ?: "$it" }
    for (module in listOf("api", "javadoc")) {
        val probe = configurations.detachedConfiguration(dependencies.create("com.atakmap.app.civ.common:$module:$sdk"))
        probe.incoming.resolutionResult.root.dependencies.forEach {
            when (it) {
                is org.gradle.api.artifacts.result.ResolvedDependencyResult -> logger.lifecycle("ATAK SDK $module: ${it.selected.id}")
                is org.gradle.api.artifacts.result.UnresolvedDependencyResult -> logger.lifecycle("ATAK SDK $module: ${causes(it.failure)}")
            }
        }
        probe.incoming
            .artifactView {
                lenient(
                    true,
                )
            }.artifacts.failures
            .forEach { logger.lifecycle("ATAK SDK $module artifact: ${causes(it)}") }
    }
}

repositories {
    // takdev adds a project repository, which hides the settings repositories here.
    google { content { excludeGroupByRegex("""com\.atakmap(\..+)?""") } }
    mavenCentral { content { excludeGroupByRegex("""com\.atakmap(\..+)?""") } }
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
    // Code that only one ATAK line needs: src/atak<major.minor>/kotlin, built only when atakVersion names that line.
    sourceSets["main"].kotlin.srcDir("src/atak${atakVersion.substringBeforeLast('.')}/kotlin")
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
            matchingFallbacks += "sdk" // takdev's devkit variants, which TPP builds with
            // The ATAK SDK's development key, from the root build script: public, so trusted in debug builds only.
            buildConfigField("String[]", serviceSigners, "{\"$sdkKeySha256\"}")
        }
        release {
            // Unsigned: TAK.gov's TPP signs it, with TAK Product Center's "ATAK Untrusted Plugin Release" key (read with
            // apksigner from TPP's signed 1.15.4 on 2026-10-27). TPP signs every third-party plugin with it, so it keeps out
            // other keys and does not prove the APK is ours (docs/04-security.md). RUNBOOK step 5 checks every TPP-signed
            // APK against this pin. A wrong pin fails closed: the release binds no service.
            buildConfigField(
                "String[]",
                serviceSigners,
                "{\"f24a38057275fcecf67be975ab803d12f75dc23581bef69cba9eb03a15bb8c17\"}", // pragma: allowlist secret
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
    bundle {
        storeArchive { enable = false } // TAK's inner signing check needs it off
        // Every language stays in the APK: the plugin picks the phone's language itself (PhoneLanguage), not ATAK's.
        language { enableSplit = false }
    }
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

// What the APK ships is locked: a new or changed library fails the build until app/gradle.lockfile is rewritten, so
// it shows in review, and the vulnerability scan reads that file (README, Vulnerabilities).
dependencyLocking { lockMode.set(LockMode.STRICT) }
configurations.matching { it.name == "civReleaseRuntimeClasspath" }.configureEach {
    resolutionStrategy.activateDependencyLocking()
}
