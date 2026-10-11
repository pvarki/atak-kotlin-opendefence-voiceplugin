pluginManagement {
    repositories {
        google()
        mavenCentral() // no Gradle plugin portal: one host less to trust
    }
}

dependencyResolutionManagement {
    repositories {
        // No Maven local, no JitPack, no dynamic versions: everything is hash-verifiable (fenced).
        google()
        mavenCentral()
    }
}

// Dependency verification fails open without its file or under a relaxed mode: refuse both,
// before any project resolves a plugin or a dependency.
check(file("gradle/verification-metadata.xml").isFile) { "gradle/verification-metadata.xml is missing" }
check(gradle.startParameter.dependencyVerificationMode == org.gradle.api.artifacts.verification.DependencyVerificationMode.STRICT) {
    "Dependency verification must stay strict"
}

rootProject.name = "atak-kotlin-opendefence-plugin-template"

include(":core")
// :app needs the ATAK SDK, which may not be redistributed; -PsdkFree=true checks everything else.
if (providers.gradleProperty("sdkFree").orNull != "true") include(":app")
