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

    buildTypes {
        // The APK to install: R8 shrinks and optimizes the app's code (the debug build carries
        // it all unshrunk), signed with the debug key for sideloading. JNI entry points
        // (native methods) are kept by the default rules.
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    testOptions {
        // Robolectric runs the real Android UI framework on the JVM; it needs the app's
        // resources and manifest merged into the unit-test classpath.
        unitTests.isIncludeAndroidResources = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.18.1")
}
