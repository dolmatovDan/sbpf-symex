plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    `java-library`
    alias(libs.plugins.ktlint)
    alias(libs.plugins.detekt)
}

val publishHint = "Publish usvm-util and usvm-core with fillRange to Maven Local first (see README)."
require(providers.gradleProperty("localUsvm").isPresent) { "Missing -PlocalUsvm. $publishHint" }
val localUsvmVersion = providers.gradleProperty("localUsvmVersion").orNull
    ?.takeIf { it.isNotBlank() } ?: error("Missing -PlocalUsvmVersion. $publishHint")

repositories {
    mavenCentral()
    exclusiveContent {
        forRepository { mavenLocal() }
        filter {
            includeModule("org.usvm", "usvm-core")
            includeModule("org.usvm", "usvm-util")
        }
    }
}

dependencies {
    implementation(platform(libs.kotlin.bom))
    // No exclude for io.ksmt: KSMT versions match usvm's (libs.versions.toml).
    implementation("org.usvm:usvm-core:$localUsvmVersion")
    implementation(libs.ksmt.core)
    implementation(libs.ksmt.yices)
    implementation(libs.kotlinx.collections.immutable)
    implementation(libs.kotlinx.serialization.json)

    testImplementation("org.jetbrains.kotlin:kotlin-test")
    testImplementation(libs.junit.jupiter.engine)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

kotlin {
    compilerOptions {
        allWarningsAsErrors = true
    }
}

detekt {
    buildUponDefaultConfig = true
    config.setFrom(rootDir.resolve("detekt.yml"))
    parallel = true
}

// check runs only the plain detekt task; detektMain and detektTest also resolve types and find more.
tasks.named("check") {
    dependsOn("detektMain", "detektTest")
}

// Tests compare the machine with the sbpf-ir lifter and runner by running sbpf-lift live. The sbpf-ir version is not
// pinned: the sibling directory (or -PsbpfIr=<path>) is used as is.
// A relative path in -PsbpfIr is resolved from the repository root, like the default path.
val sbpfIr: File = rootDir.resolve(providers.gradleProperty("sbpfIr").getOrElse("../sbpf-ir")).canonicalFile

// cargo skips the build itself if nothing changed.
val buildSbpfLift = tasks.register<Exec>("buildSbpfLift") {
    workingDir = sbpfIr
    commandLine("cargo", "build", "--release", "-p", "sbpf-lift-cli")
}

tasks.named<Test>("test") {
    // Benchmarks run only in the bench task.
    useJUnitPlatform { excludeTags("bench") }
    dependsOn(buildSbpfLift)
    systemProperty("sbpf.ir", sbpfIr.path)
    // Without these inputs, tests would be considered UP-TO-DATE after a change to the lifter or runner.
    inputs.file(sbpfIr.resolve("target/release/sbpf-lift"))
        .withPropertyName("sbpfLift").withPathSensitivity(PathSensitivity.NONE)
    inputs.dir(sbpfIr.resolve("tests/examples"))
        .withPropertyName("sbpfIrExamples").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir(sbpfIr.resolve("tests/programs/bin"))
        .withPropertyName("sbpfIrPrograms").withPathSensitivity(PathSensitivity.RELATIVE)
}

// Synthetic workloads with run metrics (machine/stats): JSON reports in build/metrics. Not part of build or CI, and
// independent of sbpf-lift: the workloads are built in Kotlin.
tasks.register<Test>("bench") {
    description = "Runs the metrics benchmarks and writes their reports to build/metrics."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("bench") }
    systemProperty("sbpf.metrics", layout.buildDirectory.dir("metrics").get().asFile.path)
    // Timings differ on every run, so a benchmark is never up to date.
    outputs.upToDateWhen { false }
    testLogging { showStandardStreams = true }
}
