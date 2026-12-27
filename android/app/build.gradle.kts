plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.ringly.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.ringly.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 48
        versionName = "2.0.1"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    androidResources {
        // Keep runtime.tgz stored as-is so AAPT2 never re-compresses or strips extensions.
        noCompress += listOf("tgz")
    }

    packaging {
        jniLibs {
            // Required so nativeLibraryDir contains executable ARM64 libnode_bin.so / libesbuild.so / libgit_bin.so on targetSdk 35.
            useLegacyPackaging = true
        }
    }

    buildFeatures {
        aidl = true
        buildConfig = true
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
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.health.connect:connect-client:1.1.0-alpha11")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
