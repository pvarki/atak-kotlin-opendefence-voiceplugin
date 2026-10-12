import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.protobuf)
    `java-test-fixtures` // test-only fixtures (CA generator, loopback servers, fake Murmur, manual scheduler)
    jacoco
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

// Link against JDK 17's API, whatever newer JDK runs the build: main, test fixtures and tests alike.
tasks.withType<KotlinJvmCompile>().configureEach { compilerOptions.freeCompilerArgs.add("-Xjdk-release=17") }
tasks.withType<JavaCompile>().configureEach { options.release = 17 } // the protoc output

// The Mumble schema becomes protobuf-lite classes. protoc is a hash-verified Maven artifact.
protobuf {
    protoc {
        artifact =
            libs.protobuf.protoc
                .get()
                .toString()
    }
    generateProtoTasks {
        all().configureEach { builtins { named("java") { option("lite") } } }
    }
}

dependencies {
    compileOnly(libs.kotlin.stdlib) // ATAK provides it at runtime
    implementation(libs.protobuf.javalite) // ATAK ships no protobuf; owner-approved (B5)
    testFixturesImplementation(libs.kotlin.stdlib)
    testFixturesImplementation(libs.protobuf.javalite) // the fake Murmur speaks the protobuf messages
    testFixturesImplementation(libs.bcpkix) // test only (B5); never on a main or app runtime classpath
    testImplementation(libs.kotlin.test.junit)
}

// The floor and the report measure our main Kotlin only: not the test fixtures, and not protoc's Java (sources
// are .kt only, no-java-sources).
tasks.withType<JacocoReportBase>().configureEach {
    classDirectories.setFrom(tasks.compileKotlin.flatMap { it.destinationDirectory })
}
tasks.jacocoTestCoverageVerification {
    setOnlyIf { true } // no test run means 0% coverage, not a skipped check
    violationRules {
        rule {
            limit {
                counter = "INSTRUCTION"
                minimum = "0.75".toBigDecimal()
            }
            limit {
                counter = "BRANCH"
                minimum = "0.75".toBigDecimal()
            }
        }
    }
}
tasks.check { dependsOn(tasks.jacocoTestCoverageVerification) }
