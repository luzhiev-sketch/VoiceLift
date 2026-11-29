plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val buildNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1

android {
    namespace = "com.luzhiev.voicelift"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.luzhiev.voicelift"
        minSdk = 31
        targetSdk = 34
        versionCode = buildNumber
        versionName = "0.1.$buildNumber"
        ndk { abiFilters += "arm64-v8a" } // DeepFilterNet native lib is ~18 MB per ABI
    }

    // Extract native libs to disk so the Shizuku engine process can load them too.
    packaging {
        jniLibs { useLegacyPackaging = true }
    }

    // Fixed key committed to this private repo so every new build installs
    // over the previous one without uninstalling.
    signingConfigs {
        create("fixed") {
            storeFile = file("voicelift.jks")
            storePassword = "voicelift"
            keyAlias = "voicelift"
            keyPassword = "voicelift"
        }
    }

    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("fixed")
        }
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("fixed")
        }
    }

    buildFeatures {
        aidl = true
        buildConfig = true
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
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("org.lsposed.hiddenapibypass:hiddenapibypass:4.3")
    implementation("io.github.kaleyravideo:android-deepfilternet:0.0.8")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.0")
}
