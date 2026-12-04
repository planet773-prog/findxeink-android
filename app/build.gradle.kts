plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.github.planet773prog.findxeink"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.planet773prog.findxeink"
        minSdk = 26
        // 34 on purpose: targeting 35 forces edge-to-edge layout on a plain Activity.
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // No release keystore in a public repo: sign with the debug key so the
            // APK installs directly. Replace with your own signingConfig if needed.
            signingConfig = signingConfigs.getByName("debug")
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
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.google.zxing:core:3.5.3")
    testImplementation("junit:junit:4.13.2")
}
