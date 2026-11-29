plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "si.uzorcic.trenazer"
    compileSdk = 34
    defaultConfig {
        applicationId = "si.uzorcic.trenazer"
        minSdk = 21
        // Android 9 phone; targeting 28 keeps the classic BLE permission model (location for scan).
        targetSdk = 28
        versionCode = 5
        versionName = "1.1.1"
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    kotlinOptions { jvmTarget = "1.8" }
    lint { abortOnError = false; checkReleaseBuilds = false }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
