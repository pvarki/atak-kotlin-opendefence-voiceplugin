import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile

plugins {
    base
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.jvm) apply false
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

// The one exception, for :audio only: it runs in the plugin APK's own process, which has no ATAK copies, and
// bundles exactly ATAK's stdlib (plan N13) plus the dependencies its own POM declares. :core and :app never pass.
val bundledStdlib =
    setOf(
        "org.jetbrains.kotlin:kotlin-stdlib:${libs.versions.kotlinStdlib.get()}",
        "org.jetbrains:annotations:13.0",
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
    val bundlesStdlib = project.path == ":audio"
    configurations
        .matching { it.name.endsWith("RuntimeClasspath", ignoreCase = true) && !it.name.contains("test", ignoreCase = true) }
        .configureEach {
            resolutionStrategy.eachDependency {
                val coordinates = "${requested.group}:${requested.name}:${requested.version}"
                check(!atakShips.matches(requested.group) || (bundlesStdlib && coordinates in bundledStdlib)) {
                    "ATAK ships $coordinates; declare it compileOnly"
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
