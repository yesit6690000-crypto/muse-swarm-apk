plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.museswarm.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.museswarm.app"
        minSdk = 26
        targetSdk = 34
        versionCode = (System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1) + 40
        versionName = "17.0-UltraIntercom"
    }

    val keystoreFile = file("museswarm-signing.jks")
    signingConfigs {
        if (keystoreFile.exists()) {
            create("persistent") {
                storeFile = keystoreFile
                storePassword = System.getenv("KEYSTORE_PASS") ?: "museswarm_secret_key"
                keyAlias = System.getenv("KEY_ALIAS") ?: "museswarm"
                keyPassword = System.getenv("KEY_PASS") ?: "museswarm_secret_key"
            }
        }
    }

    buildTypes {
        getByName("debug") {
            if (keystoreFile.exists()) {
                signingConfig = signingConfigs.getByName("persistent")
            }
        }
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            if (keystoreFile.exists()) {
                signingConfig = signingConfigs.getByName("persistent")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    buildFeatures {
        compose = true
    }
    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.14"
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
    implementation(platform("androidx.compose:compose-bom:2024.06.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.activity:activity-compose:1.9.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.3")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
