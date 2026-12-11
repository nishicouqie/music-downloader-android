plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.nishicouqie.musicdl"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.nishicouqie.musicdl"
        minSdk = 24
        targetSdk = 34
        versionCode = 3
        versionName = "1.2"
    }

    buildFeatures {
        // 让 Bridge 能读到 VERSION_NAME，避免版本号两处维护走样
        buildConfig = true
    }

    signingConfigs {
        create("release") {
            storeFile = file("../keystore/musicdl.jks")
            storePassword = "musicdl2026"
            keyAlias = "musicdl"
            keyPassword = "musicdl2026"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = signingConfigs.getByName("release")
        }
        debug {
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    lint {
        abortOnError = false
    }
}

dependencies {
    implementation("androidx.documentfile:documentfile:1.0.1")
}
