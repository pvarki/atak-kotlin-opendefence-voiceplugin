plugins {
    alias(libs.plugins.kotlin.jvm)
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

dependencies {
    compileOnly(libs.kotlin.stdlib) // ATAK provides it at runtime
    testImplementation(libs.kotlin.test.junit)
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
