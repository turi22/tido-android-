plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "id.thuhri.tido"
    compileSdk = 34

    defaultConfig {
        applicationId = "id.thuhri.tido"
        minSdk = 24
        targetSdk = 34
        versionCode = 15
        versionName = "0.15-release"
    }

    signingConfigs {
        create("release") {
            val ksPath = System.getenv("TIDO_KEYSTORE_PATH")
            if (!ksPath.isNullOrBlank()) {
                storeFile = file(ksPath)
                storePassword = System.getenv("TIDO_KEY_PASS") ?: "tido"
                keyAlias = "tido"
                keyPassword = System.getenv("TIDO_KEY_PASS") ?: "tido"
            }
        }
    }

    buildTypes {
        
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.media3:media3-exoplayer:1.3.1")
    implementation("androidx.media3:media3-exoplayer-dash:1.3.1")
    implementation("androidx.media3:media3-session:1.3.1")
    implementation("androidx.media3:media3-common:1.3.1")
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.3.1+2")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.4")
    implementation("com.google.guava:guava:33.0.0-android")
}
