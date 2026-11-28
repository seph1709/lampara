plugins {
    id("com.android.application")
}

android {
    namespace = "dev.lampara.spike"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.lampara.spike"
        // API 29 is where the "no exec from app data" rule starts; targeting a current API
        // keeps every modern restriction switched on, so the spike tests the real conditions.
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "0.0.1-spike"
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    packaging {
        jniLibs {
            // Extract native libraries to nativeLibraryDir on install: the loader is executed
            // from there, which requires a real file, not one stored inside the APK.
            useLegacyPackaging = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
