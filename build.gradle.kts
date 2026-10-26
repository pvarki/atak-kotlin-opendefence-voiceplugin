import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.dsl.ApkSigningConfig
import com.android.build.api.variant.AndroidComponentsExtension
import org.gradle.api.artifacts.result.UnresolvedDependencyResult
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile
import org.w3c.dom.Element
import java.util.Properties
import javax.xml.parsers.DocumentBuilderFactory

plugins {
    base
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.jvm) apply false
}

// Settings come from any Gradle property source, as the SDK's own template reads them (TPP's log does not show how it
// sets takrepo.*), else the gitignored local.properties; never from a committed gradle.properties. Read once here; the
// modules take extra["prop"], and extra["localProperties"] for what only local.properties says (the root project is
// configured before them).
val localProperties =
    Properties().apply {
        rootDir
            .resolve("local.properties")
            .takeIf { it.isFile }
            ?.reader()
            ?.use(::load)
    }
val prop: (String) -> String? = { key -> findProperty(key)?.toString() ?: localProperties.getProperty(key) }

// A committed setting would reach every build, TPP's included, and takrepo.url picks where the trusted com.atakmap
// artifacts come from.
val committed =
    allprojects
        .map { it.projectDir.resolve("gradle.properties") }
        .filter { it.isFile }
        .flatMap { file ->
            Properties()
                .apply { file.reader().use(::load) }
                .let { p -> p.stringPropertyNames().map { it to p.getProperty(it) } }
        }
// Gradle also turns systemProp.org.gradle.project.<key> and -Dorg.gradle.project.<key> (in org.gradle.jvmargs) into
// project properties.
check(
    committed.none { (key, value) ->
        key.startsWith("takrepo.") || key == "sdk.path" || key.startsWith("sdk.path.") || key == "takdev.plugin" ||
            "org.gradle.project." in key || "org.gradle.project." in value
    },
) {
    "takrepo.*, sdk.path, sdk.path.<line>, takdev.plugin and org.gradle.project.* must not be in a committed gradle.properties"
}
extra["prop"] = prop
extra["localProperties"] = localProperties

// The SDK development key from the four takDebugKey settings, for :app's debug APK and :audio's instrumented test
// APK (extra["takDebugKey"]). It changes [config] only when all four exist, so a missing one never nulls AGP's
// debug config, and says whether it did.
val takDebugKey: (ApkSigningConfig) -> Boolean = { config ->
    val (keyFile, storePass, alias, keyPass) =
        listOf("takDebugKeyFile", "takDebugKeyFilePassword", "takDebugKeyAlias", "takDebugKeyPassword").map(prop)
    if (keyFile != null && storePass != null && alias != null && keyPass != null) {
        config.storeFile = rootProject.file(keyFile) // absolute stays absolute; relative means the repo root
        config.storePassword = storePass
        config.keyAlias = alias
        config.keyPassword = keyPass
        true
    } else {
        false
    }
}
extra["takDebugKey"] = takDebugKey

// The SHA-256 digest of that key's certificate (apksigner verify --print-certs on a debug APK): public, so a debug
// build's one pin on either side of the binder, :app's for the service and :audio's for ATAK (extra["sdkKeySha256"]).
extra["sdkKeySha256"] = "ccb0994def1e512877a02bf84ef1099ebae3d156dd78e638b77f5c31c9ac7234" // pragma: allowlist secret

/**
 * Fails unless the merged [manifest] exports exactly [exported] (extra["surfaceExported"] of its module), requests
 * exactly [permissions] (extra["surfacePermissions"]), declares exactly the foreground-service types
 * [serviceTypes] (extra["surfaceServiceTypes"]) and runs each component in its process from [processes]
 * (extra["surfaceProcesses"]), or in the default process when it has no entry. Anything but an absent attribute or
 * a literal false counts as exported, so a resource reference cannot hide one.
 */
fun checkManifestSurface(
    manifest: File,
    exported: Set<String>,
    permissions: Set<String>,
    serviceTypes: Set<String>,
    processes: Map<String, String>,
) {
    val ns = "http://schemas.android.com/apk/res/android"
    val doc =
        DocumentBuilderFactory
            .newInstance()
            .apply {
                isNamespaceAware = true
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            }.newDocumentBuilder()
            .parse(manifest)

    fun elements(vararg tags: String) =
        tags.flatMap { tag ->
            doc.getElementsByTagName(tag).let { l ->
                List(l.length) {
                    l.item(it) as Element
                }
            }
        }
    val exportedFound =
        elements("activity", "activity-alias", "service", "receiver", "provider")
            .filter { it.getAttributeNS(ns, "exported") !in setOf("", "false") }
            .map { it.getAttributeNS(ns, "name") }
            .toSet()
    val permissionsFound = elements("uses-permission", "uses-permission-sdk-23").map { it.getAttributeNS(ns, "name") }.toSet()
    val serviceTypesFound =
        elements("service")
            .map { it.getAttributeNS(ns, "foregroundServiceType") }
            .filter { it.isNotEmpty() }
            .flatMap { it.split('|') }
            .toSet()
    val processesFound =
        elements("activity", "activity-alias", "service", "receiver", "provider")
            .filter { it.getAttributeNS(ns, "process").isNotEmpty() }
            .associate { it.getAttributeNS(ns, "name") to it.getAttributeNS(ns, "process") }
    check(exportedFound == exported) { "Exported components: $exportedFound" }
    check(permissionsFound == permissions) { "Requested permissions: $permissionsFound" }
    check(serviceTypesFound == serviceTypes) { "Foreground-service types: $serviceTypesFound" }
    check(processesFound == processes) { "Component processes: $processesFound" }
}

// Plugin code runs on ATAK's kotlin-stdlib: compile every module for exactly that level.
val atakKotlin =
    KotlinVersion.fromVersion(
        libs.versions.kotlinStdlib
            .get()
            .substringBeforeLast('.'),
    )

// ATAK ships these groups at runtime and its copies win: the SDK's docs/dependencies.txt
// (civReleaseRuntimeClasspath, test libraries left out), plus libraries vendored into main.jar.
// Declare them compileOnly.
val atakShips =
    Regex(
        listOf(
            """androidx(\..+)?""",
            """org\.jetbrains(\.kotlinx?)?""",
            """com\.squareup\.(okhttp3|okio)""",
            """com\.google\.(guava|errorprone|code\.findbugs)""",
            """gov\.tak(\..+)?""",
            """io\.github\.missioncommand""",
            """org\.greenrobot|com\.caverock|com\.github\.mik3y|org\.gavaghan|javax\.inject|org\.jspecify""",
            """org\.simpleframework|org\.apache\.sanselan|commons-lang|com\.ekito(\..+)?|ch\.acra|org\.achartengine|org\.gdal""",
        ).joinToString("|"),
    )

// The one exception: :audio runs in the plugin APK's own process, which has no ATAK copies, and bundles exactly
// ATAK's stdlib (plan N13) plus the dependencies its own POM declares. :app ships :audio in the APK, so the stdlib
// reaches its runtime classpaths through the dependency on :audio, which excludes the annotations (no runtime
// use). :app's own code still compiles against the stdlib compileOnly, and the release keep rules leave kotlin.*
// where ATAK's copy wins. :core never passes.
val kotlinStdlib = "org.jetbrains.kotlin:kotlin-stdlib:${libs.versions.kotlinStdlib.get()}"
val bundledStdlib =
    mapOf(
        ":audio" to setOf(kotlinStdlib, "org.jetbrains:annotations:13.0"),
        ":app" to setOf(kotlinStdlib),
    )

subprojects {
    tasks.withType<KotlinJvmCompile>().configureEach {
        compilerOptions {
            jvmTarget = JvmTarget.JVM_17
            apiVersion = atakKotlin // no API newer than ATAK's runtime
            languageVersion = atakKotlin
            allWarningsAsErrors = true
            // ATAK's release mapping breaks invokedynamic lambdas.
            freeCompilerArgs.addAll("-Xlambdas=class", "-Xsam-conversions=class")
        }
    }
    val bundled = bundledStdlib[project.path].orEmpty()
    val runtimeClasspaths =
        configurations.matching {
            it.name.endsWith("RuntimeClasspath", ignoreCase = true) && !it.name.contains("test", ignoreCase = true)
        }
    runtimeClasspaths.configureEach {
        resolutionStrategy.eachDependency {
            val coordinates = "${requested.group}:${requested.name}:${requested.version}"
            check(!atakShips.matches(requested.group) || coordinates in bundled) {
                "ATAK ships $coordinates; declare it compileOnly"
            }
        }
    }
    // No task of :core resolves its own runtime classpath, and :app's exception now lets the stdlib through, so
    // check resolves every guarded classpath itself: the guard sees each module's own dependencies.
    val checkAtakShips =
        tasks.register("checkAtakShips") {
            group = LifecycleBasePlugin.VERIFICATION_GROUP
            description = "Resolves every runtime classpath through the ATAK-ships guard."
            doLast {
                runtimeClasspaths.forEach { classpath ->
                    classpath.incoming.resolutionResult.allDependencies
                        .filterIsInstance<UnresolvedDependencyResult>()
                        .firstOrNull()
                        ?.let { throw GradleException("${classpath.name}: ${it.failure.message}", it.failure) }
                }
            }
        }
    plugins.withType<LifecycleBasePlugin> { tasks.named("check") { dependsOn(checkAtakShips) } }

    // Each APK module's whole surface (plan §4.5), one check for all, against the module's own expected sets. A
    // module that sets none fails to configure.
    listOf("com.android.application", "com.android.library").forEach { id ->
        plugins.withId(id) {
            extensions.getByType(AndroidComponentsExtension::class.java).onVariants { variant ->
                @Suppress("UNCHECKED_CAST")
                val expected = listOf("surfaceExported", "surfacePermissions", "surfaceServiceTypes").map { extra[it] as Set<String> }

                @Suppress("UNCHECKED_CAST")
                val processes = extra["surfaceProcesses"] as Map<String, String>
                val manifest = variant.artifacts.get(SingleArtifact.MERGED_MANIFEST)
                val checkSurface =
                    tasks.register("check${variant.name.replaceFirstChar { it.uppercase() }}ManifestSurface") {
                        group = LifecycleBasePlugin.VERIFICATION_GROUP
                        description = "Checks the merged manifest's exported components, permissions, service types and processes."
                        inputs.file(manifest)
                        doLast { checkManifestSurface(manifest.get().asFile, expected[0], expected[1], expected[2], processes) }
                    }
                tasks.named("check") { dependsOn(checkSurface) }
            }
        }
    }
}

val ktlint by configurations.creating
dependencies {
    ktlint(libs.ktlint.cli) {
        attributes { attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL)) }
    }
}
val ktlintPatterns = listOf("**/src/**/*.kt", "**/*.kts", "!**/build/**", "!.gradle-home/**")
val ktlintCheck by tasks.registering(JavaExec::class) {
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    description = "Checks Kotlin style."
    classpath = ktlint // a hash-verified Maven artifact, not a downloaded script
    mainClass = "com.pinterest.ktlint.Main"
    args(ktlintPatterns)
}
tasks.check { dependsOn(ktlintCheck) }
tasks.register<JavaExec>("ktlintFormat") {
    description = "Fixes Kotlin style."
    classpath = ktlint
    mainClass = "com.pinterest.ktlint.Main"
    args(listOf("--format") + ktlintPatterns)
}
