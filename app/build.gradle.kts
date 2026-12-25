plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.musicstudiopro"
    compileSdk = 35

    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "com.musicstudiopro"
        minSdk = 29
        targetSdk = 35

        versionCode = 24
        versionName = "1.2.8.1"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            abiFilters += if (project.hasProperty("runtimeEmulator")) "x86_64" else "arm64-v8a"
        }
        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=c++_shared", "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    sourceSets.getByName("main").jniLibs.srcDir("src/main/cpp/fluidsynth/dependencies")

    val signingPath = System.getenv("MSP_KEYSTORE_PATH")
    if (project.hasProperty("finalRelease")) {
        require(!signingPath.isNullOrBlank() && file(signingPath).isFile) { "Final release requires the existing personal keystore" }
        require(!System.getenv("MSP_KEYSTORE_PASSWORD").isNullOrBlank()) { "Missing signing store password" }
        require(!System.getenv("MSP_KEY_PASSWORD").isNullOrBlank()) { "Missing signing key password" }
        require((System.getenv("MSP_KEY_ALIAS") ?: "musicstudio") == "musicstudio") { "Unexpected signing alias" }
        require(!project.hasProperty("runtimeEmulator")) { "Final release must target ARM64" }
    }
    if (!signingPath.isNullOrBlank()) {
        signingConfigs.create("personal") {
            storeFile = file(signingPath)
            storePassword = System.getenv("MSP_KEYSTORE_PASSWORD")
            keyAlias = System.getenv("MSP_KEY_ALIAS") ?: "musicstudio"
            keyPassword = System.getenv("MSP_KEY_PASSWORD")
        }
    }
    buildTypes {
        if (!signingPath.isNullOrBlank()) {
            getByName("debug").signingConfig = signingConfigs.getByName("personal")
            getByName("release").signingConfig = signingConfigs.getByName("personal")
        }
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

    androidResources {
        noCompress += listOf("onnx", "sf2", "data", "f32")
    }
}

dependencies {
    implementation("com.google.android.gms:play-services-auth:21.3.0")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    implementation(
        files("libs/onnxruntime-android-1.32.0.aar")
    )

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.google.android.material:material:1.12.0")
}

