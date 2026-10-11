import com.android.build.api.artifact.SingleArtifact
import org.w3c.dom.Element
import java.util.Properties
import javax.xml.parsers.DocumentBuilderFactory

buildscript {
    // This block compiles on its own, without the imports or the script's other declarations.
    // Settings come from -P or the gitignored local.properties only, never the committed gradle.properties.
    val local =
        java.util.Properties().apply {
            rootDir
                .resolve("local.properties")
                .takeIf { it.isFile }
                ?.reader()
                ?.use(::load)
        }
    project.extensions.extraProperties["localProperties"] = local

    fun prop(key: String): String? = project.gradle.startParameter.projectProperties[key] ?: local.getProperty(key)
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

// Read once, in the buildscript block above.
val local = extra["localProperties"] as Properties

fun prop(key: String): String? = gradle.startParameter.projectProperties[key] ?: local.getProperty(key)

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
    namespace = "fi.opendefence.atak.plugintemplate"
    compileSdk = 36
    defaultConfig {
        minSdk = 21
        targetSdk = 36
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
    // Set only when all four settings exist, so a missing one never nulls AGP's debug config.
    val (keyFile, storePass, alias, keyPass) =
        listOf("takDebugKeyFile", "takDebugKeyFilePassword", "takDebugKeyAlias", "takDebugKeyPassword").map(::prop)
    if (keyFile != null && storePass != null && alias != null && keyPass != null) {
        signingConfigs.getByName("debug") {
            storeFile = rootProject.file(keyFile) // absolute stays absolute; relative means the repo root
            storePassword = storePass
            keyAlias = alias
            keyPassword = keyPass
        }
    } else {
        logger.warn("No takDebugKey* settings in local.properties: debug APKs get the Android debug key, which developer ATAK refuses")
    }
    buildTypes {
        debug { matchingFallbacks += "sdk" } // takdev's devkit variants; which mode TPP builds in is unproven (D7)
        release {
            // Unsigned: TAK.gov's TPP signs it.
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
    packaging { jniLibs { useLegacyPackaging = true } } // takdev's lint fails release builds without it
    bundle { storeArchive { enable = false } } // TAK's inner signing check needs it off
    lint {
        warningsAsErrors = true
    }
}

// The merged manifest exports exactly the discovery stub and requests no permission. Anything but an absent
// attribute or a literal false counts as exported, so a resource reference cannot hide one.
androidComponents.onVariants { variant ->
    val manifest = variant.artifacts.get(SingleArtifact.MERGED_MANIFEST)
    val checkSurface =
        tasks.register("check${variant.name.replaceFirstChar { it.uppercase() }}ManifestSurface") {
            group = LifecycleBasePlugin.VERIFICATION_GROUP
            inputs.file(manifest)
            doLast {
                val ns = "http://schemas.android.com/apk/res/android"
                val doc =
                    DocumentBuilderFactory
                        .newInstance()
                        .apply {
                            isNamespaceAware = true
                            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                        }.newDocumentBuilder()
                        .parse(manifest.get().asFile)

                fun names(
                    vararg tags: String,
                    keep: (Element) -> Boolean = { true },
                ) = tags
                    .flatMap { tag -> doc.getElementsByTagName(tag).let { l -> List(l.length) { l.item(it) as Element } } }
                    .filter(keep)
                    .map { it.getAttributeNS(ns, "name") }
                    .toSet()
                val exported =
                    names("activity", "activity-alias", "service", "receiver", "provider") {
                        it.getAttributeNS(ns, "exported") !in setOf("", "false")
                    }
                val permissions = names("uses-permission", "uses-permission-sdk-23")
                check(exported == setOf("com.atakmap.app.component")) { "Exported components: $exported" }
                check(permissions.isEmpty()) { "Requested permissions: $permissions" }
            }
        }
    tasks.named("check") { dependsOn(checkSurface) }
}

dependencies {
    implementation(project(":core"))
    compileOnly(libs.kotlin.stdlib) // ATAK provides it; takdev adds ATAK's main.jar compileOnly
}
