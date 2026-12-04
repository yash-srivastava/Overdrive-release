// Launcher rails contract (com.overdrive.rails): the AIDL interfaces, the parcelables, the launcher's client helper
// (RailsClient) and core's server base (RailsServer). Shared by the main app, whose shell-UID daemon hosts the rails,
// and by the launcher. Plain Android plus androidx.core only: no Kotlin runtime, no coroutines.
plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.overdrive.rails"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        minSdk = 28
    }

    buildFeatures {
        aidl = true
        buildConfig = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    lint {
        abortOnError = false
    }
}

dependencies {
    implementation(libs.androidx.core)
}
