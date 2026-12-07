import com.android.build.api.artifact.SingleArtifact

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.roborazzi)
}

/**
 * Whether the engine module holds prebuilt native libraries (brain/src/<source set>/jniLibs/<abi>/<name>.so). Asked as
 * a value source, which Gradle asks again at every build: a stored configuration is not reused across the moment the
 * first library appears.
 */
abstract class BrainNativeLibraries : ValueSource<Boolean, BrainNativeLibraries.Parameters> {
    interface Parameters : ValueSourceParameters {
        val sources: DirectoryProperty
    }

    override fun obtain(): Boolean = parameters.sources.get().asFile.walkTopDown()
        .any { it.isFile && it.extension == "so" && it.parentFile?.parentFile?.name == "jniLibs" }
}

val brainShipsNativeLibraries: Boolean =
    providers.of(BrainNativeLibraries::class) { parameters.sources.set(rootProject.layout.projectDirectory.dir("brain/src")) }.get()

android {
    namespace = "com.aicontrolcenter.app"
    compileSdk { version = release(37) { minorApiLevel = 2 } }

    defaultConfig {
        applicationId = "com.aicontrolcenter.hq"
        minSdk = 28
        targetSdk = 36
        versionCode = 20
        versionName = "0.6.0-preview12"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Every build is signed with the same key so that a newer build installs over an older one
    // without uninstalling (which would wipe locally stored agents, memories and keys).
    // By default that is the development key committed in keystore/, which is public: anyone
    // can sign with it. To sign with a private key instead, point AICC_KEYSTORE_FILE at a
    // keystore and set AICC_KEYSTORE_PASSWORD, AICC_KEY_ALIAS and AICC_KEY_PASSWORD (CI reads
    // them from repository secrets; see README).
    val privateKeystore: String? = System.getenv("AICC_KEYSTORE_FILE")?.takeIf { it.isNotBlank() }
    signingConfigs {
        create("shared") {
            if (privateKeystore != null) {
                storeFile = file(privateKeystore)
                storePassword = System.getenv("AICC_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("AICC_KEY_ALIAS")
                keyPassword = System.getenv("AICC_KEY_PASSWORD")
            } else {
                storeFile = rootProject.file("keystore/debug.keystore")
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        debug { signingConfig = signingConfigs.getByName("shared") }
        release {
            // Not debuggable, so adb cannot read the app's data. Code shrinking stays off until
            // keep rules have been proven on a device; the rules are ready in proguard-rules.pro.
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("shared")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
        // Phase 6 (WP6): the binder interfaces between the app and its isolated script process.
        // R8 stays off (release above), so the generated stubs, the job and the isolated service need no keep rules.
        aidl = true
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all { it.systemProperty("robolectric.graphicsMode", "NATIVE") }
        }
    }

    packaging {
        resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" }
        // The on-phone engine (module :brain) finds the libraries for this phone's processor in a folder at run time, so
        // from the moment :brain ships native libraries they are extracted when the app is installed. Until then the
        // packaging stays as it is.
        if (brainShipsNativeLibraries) jniLibs { useLegacyPackaging = true }
    }
}

/*
 * Phase 6 (rules 22 and 23; wave 3, WP8): the unit tests read the merged manifests of both build types, so
 * `MergedManifestTest` checks what each APK really declares (permissions, exported components, the main activity's one
 * filter) with the libraries' entries included. The release one matters most: the debug one also merges an exported test
 * activity (ui-test-manifest) and the debug-only script probe. AGP builds unit tests for debug only, so the release
 * manifest is handed to them here; asking for it makes Gradle merge it first.
 */
val mergedManifests = mapOf("release" to objects.fileProperty(), "debug" to objects.fileProperty())
androidComponents {
    onVariants { variant -> mergedManifests[variant.buildType]?.set(variant.artifacts.get(SingleArtifact.MERGED_MANIFEST)) }
}

/** Hands a merged manifest's path to the tests, as an input of the test task (so a manifest change runs them again). */
class MergedManifestArgument(
    @get:Input val buildType: String,
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) val manifest: Provider<RegularFile>,
) : CommandLineArgumentProvider {
    override fun asArguments(): Iterable<String> = listOf("-Daicc.mergedManifest.$buildType=${manifest.get().asFile.absolutePath}")
}

// The stub gate of wave 3 (Phase6StubGateTest): `-Paicc.stubGate=final` asks for the final gate, no stub left at all.
val stubGate: String = providers.gradleProperty("aicc.stubGate").getOrElse("")

tasks.withType<Test>().configureEach {
    mergedManifests.forEach { (buildType, file) -> jvmArgumentProviders.add(MergedManifestArgument(buildType, file)) }
    systemProperty("aicc.stubGate", stubGate)
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":core"))
    implementation(project(":framework"))
    implementation(project(":memory"))
    implementation(project(":data"))
    implementation(project(":device"))
    implementation(project(":brain"))
    implementation(project(":providers"))
    implementation(project(":providers-anthropic"))

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.kotlinx.coroutines.android)

    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    testImplementation(project(":testkit"))
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.junit)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.androidx.test.ext.junit)
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.robolectric)
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.compose)
    testImplementation(libs.roborazzi.junit.rule)

    // On a device (Phase 6, WP6's ScriptProcessDeviceTest): as in :device, without :testkit, whose method names with
    // spaces cannot be dexed for devices below API 30.
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.kotlin.test)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation("androidx.test:runner:1.7.0")
}
