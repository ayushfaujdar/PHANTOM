import org.gradle.api.tasks.testing.Test

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

android {
    namespace = "com.phantom"
    compileSdk = 36
    // AGP 8.11 defaults to build-tools 35.0.0; we target API 36, so pin the
    // matching revision explicitly (Android Studio installs it on demand).
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "com.phantom"
        minSdk = 28
        targetSdk = 36
        versionCode = 5
        versionName = "0.5.0"
        // ONNX Runtime ships native libraries for 4 ABIs (~150 MB
        // total); the user's phone is arm64, so keep only arm64-v8a
        // and the APK grows by ~17 MB instead of ~110 MB. (If a
        // different-ABI device ever needs support, add its filter
        // here and accept the size cost.)
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        // AGP does not generate BuildConfig unless asked (PhantomServer
        // and MainActivity read VERSION_NAME from it).
        buildConfig = true
    }

    packaging {
        resources {
            // Kotlin multiplatform compiler metadata (the commonMain/,
            // nonJvmMain/ and nativeMain/ trees and .knm files) ships
            // inside several multiplatform-published AndroidX jars (e.g.
            // lifecycle-common, annotation and collection all carry
            // commonMain/default/manifest), which fails
            // :app:mergeDebugJavaResource on duplicate paths. These files
            // are only used when compiling Kotlin multiplatform code and
            // are never read at Android runtime, so excluding them from
            // the APK is safe.
            excludes += "commonMain/**"
            excludes += "nonJvmMain/**"
            excludes += "nativeMain/**"
            excludes += "**/*.knm"
            // Multiplatform project-structure metadata, duplicated
            // across the same jars; compile-time only, never read at
            // Android runtime.
            excludes += "META-INF/kotlin-project-structure-metadata.json"
        }
    }
}

// AndroidX collection multiplatform migration: collection-ktx was
// discontinued after 1.2.0 and its contents moved into collection
// 1.4.x (collection-jvm). Compose's ui-unit-android still declares a
// runtime dependency on collection-ktx:1.2.0, whose 13 classes are
// all duplicated in collection-jvm:1.4.4 (verified by comparing the
// jars), which fails :app:checkDebugDuplicateClasses. Excluding it
// loses nothing — online builds avoid this via Gradle Module
// Metadata, which this POM-only local repo does not carry.
configurations.all {
    exclude(group = "androidx.collection", module = "collection-ktx")
}

// The forked test JVM talks back to the Gradle daemon over a localhost
// socket; in this VM IPv6 loopback is blocked, so without this the test
// executor exits before running any tests (no results are even written).
tasks.withType<Test> {
    jvmArgs("-Djava.net.preferIPv4Stack=true")
}

dependencies {
    // --- Ktor embedded server (the phone IS the server) ---
    implementation("io.ktor:ktor-server-core-jvm:2.3.12")
    implementation("io.ktor:ktor-server-cio-jvm:2.3.12")
    implementation("io.ktor:ktor-server-content-negotiation-jvm:2.3.12")
    implementation("io.ktor:ktor-server-status-pages-jvm:2.3.12")
    implementation("io.ktor:ktor-serialization-kotlinx-json-jvm:2.3.12")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json-jvm:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // --- Room local database (metadata only; media stays in MediaStore) ---
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")

    // --- Jetpack Compose control-panel UI ---
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.compose.ui:ui:1.7.2")
    implementation("androidx.compose.ui:ui-tooling-preview:1.7.2")
    implementation("androidx.compose.material3:material3:1.3.0")

    // --- QR codes for pairing (Phase 2): ZXing core is pure Java, no
    // Android dependencies, so it also stays usable in JVM unit tests ---
    implementation("com.google.zxing:core:3.5.3")

    // --- Storage Access Framework helpers (Phase 3 File Manager):
    // DocumentFile wraps the DocumentsContract APIs for granted trees ---
    implementation("androidx.documentfile:documentfile:1.0.1")

    // --- On-device ML inference (Phase 4 Smart Search): ONNX Runtime.
    // Group is com.microsoft.onnxruntime (there is no ai.onnxruntime
    // group on Maven Central). 1.20.0 is pinned deliberately: its
    // arm64 libonnxruntime.so is 16.8 MB, while 1.32.0's is 36.3 MB
    // for no feature this project needs (see docs/architecture.md). ---
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.20.0")

    // --- JVM unit tests: Ktor testApplication exercises the real routes
    // with a fake DeviceInfoProvider (no Android framework needed) ---
    testImplementation("io.ktor:ktor-server-test-host-jvm:2.3.12")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit:2.0.21")
}
