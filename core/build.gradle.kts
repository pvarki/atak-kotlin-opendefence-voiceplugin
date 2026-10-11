plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.protobuf)
    jacoco
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

tasks.compileKotlin {
    // Link against JDK 17's API, whatever newer JDK runs the build.
    compilerOptions.freeCompilerArgs.add("-Xjdk-release=17")
}
tasks.compileJava { options.release = 17 } // the protoc output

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
    testImplementation(libs.kotlin.test.junit)
}

// The floor and the report measure our Kotlin. Sources are .kt only (no-java-sources), so every Java class is protoc's.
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
