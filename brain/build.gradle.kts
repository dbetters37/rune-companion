plugins {
    alias(libs.plugins.android.library)
}

// The engine of "On this phone": the processes that load a model file and answer on a channel inside the phone, and
// the host in the app's main process that starts, lends and stops them.
//
// The native libraries are NOT built here. They are built from the pinned llama.cpp commit by
// tools/brain/build-native.sh and committed: src/main/jniLibs/arm64-v8a for the phone (every build type) and
// src/debug/jniLibs/x86_64 for the emulator (debug builds only, so a release carries arm64 alone for these).
// tools/brain/native-manifest.txt lists them; NativeLibrariesTest compares the two.
android {
    namespace = "com.aicontrolcenter.brain"
    compileSdk { version = release(37) { minorApiLevel = 2 } }

    defaultConfig {
        minSdk = 28
        consumerProguardFiles("consumer-rules.pro")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildFeatures {
        // The engine process's binder interface (src/main/aidl).
        aidl = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        // For this module's own device tests: the engine picks its processor code from FILES in the native library
        // folder, so the libraries must be unpacked at install. The app's build file does the same for the app.
        jniLibs { useLegacyPackaging = true }
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            // NativeLibrariesTest reads the committed libraries and their manifest from the source tree.
            all {
                it.systemProperty("aicc.brainDir", projectDir.path)
                it.systemProperty("aicc.nativeManifest", rootProject.file("tools/brain/native-manifest.txt").path)
            }
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// The committed libraries and their manifest are inputs of the unit tests, so a change to them alone runs the tests
// again instead of reporting them UP-TO-DATE.
tasks.withType<Test>().configureEach {
    inputs.files(fileTree(projectDir) { include("src/*/jniLibs/**/*.so") })
        .withPropertyName("committedNativeLibraries")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.files(rootProject.file("tools/brain/native-manifest.txt"))
        .withPropertyName("nativeManifest")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

dependencies {
    api(project(":core"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.core.ktx)
    // The host's own requests to an engine (health while it loads, "Test this model"), over the same socket factory
    // the provider's client uses.
    implementation(libs.okhttp)

    testImplementation(project(":testkit"))
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.androidx.test.ext.junit)
    testImplementation(libs.robolectric)

    // On a device or the emulator. :testkit is absent, as in :device: its method names with spaces cannot be dexed
    // for devices below API 30.
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.kotlin.test)
    androidTestImplementation(libs.kotlinx.coroutines.android)
    androidTestImplementation(libs.okhttp)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation("androidx.test:runner:1.7.0")
}
