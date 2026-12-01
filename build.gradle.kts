plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.roborazzi) apply false
}

// A test that hangs must not hold the build, and tools/gw's machine-wide lock, for ever: every test
// task gives up after this long (a full run of the slowest module takes about a minute). A run that
// is slow on purpose (a test against a real model on the build machine) raises it for that one
// build with -PtestTimeoutMinutes=N.
val testTimeoutMinutes: Long = providers.gradleProperty("testTimeoutMinutes").orNull?.let { given ->
    given.toLongOrNull()?.takeIf { it > 0 } ?: throw GradleException("-PtestTimeoutMinutes takes a whole number of minutes above 0, not \"$given\".")
} ?: 20L

subprojects {
    tasks.withType<Test>().configureEach {
        timeout.set(java.time.Duration.ofMinutes(testTimeoutMinutes))
    }
}
