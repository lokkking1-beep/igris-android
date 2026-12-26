plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.igris.assistant"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.igris.assistant"
        minSdk = 24
        targetSdk = 34
        versionCode = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 100
        versionName = "1.0.0"
    }

    androidResources {
        noCompress += listOf("mp3", "wav")
    }

    
    signingConfigs {
        create("igrisDebug") {
            val ks = file("${rootDir}/igris.keystore")
            if (ks.exists()) {
                storeFile = ks
                storePassword = System.getenv("IGRIS_STORE_PASS") ?: "igris12345"
                keyAlias = System.getenv("IGRIS_KEY_ALIAS") ?: "igris"
                keyPassword = System.getenv("IGRIS_KEY_PASS") ?: "igris12345"
            }
        }
    }

    buildTypes {
        getByName("debug") {
            val ks = file("${rootDir}/igris.keystore")
            if (ks.exists()) {
                signingConfig = signingConfigs.getByName("igrisDebug")
            }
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
}

dependencies {
    implementation("com.alphacephei:vosk-android:0.3.47")

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
}
