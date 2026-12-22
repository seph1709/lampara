import java.util.Properties

plugins {
    id("com.android.application")
}

// The release key, kept outside the repository: ~/.android/lampara-release.properties names its
// storeFile, storePassword, keyAlias and keyPassword. Every machine that has it signs releases
// alike, so an update installs over the last one. Without it, releases take the debug key.
val releaseKey = Properties().apply {
    val f = file(System.getProperty("user.home") + "/.android/lampara-release.properties")
    if (f.isFile) f.inputStream().use { load(it) }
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
        versionCode = 3
        versionName = "0.0.3-spike"
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    // Two apps from this code: lampara (the Linux desktop and terminal) and Sulo (games only:
    // its own Ubuntu, set up for games without questions; the terminal is its hidden
    // Developer screen). Installed side by side, each with its own data.
    flavorDimensions += "app"
    productFlavors {
        create("lampara") {
            dimension = "app"
            applicationId = "dev.lampara.spike"
        }
        create("sulo") {
            dimension = "app"
            applicationId = "dev.sulo.games"
            versionName = "0.1.0"
        }
    }

    buildFeatures {
        buildConfig = true
    }

    packaging {
        jniLibs {
            // Extract native libraries to nativeLibraryDir on install: the loader is executed
            // from there, which requires a real file, not one stored inside the APK.
            useLegacyPackaging = true
        }
    }

    signingConfigs {
        if (!releaseKey.isEmpty()) {
            create("release") {
                storeFile = file(releaseKey.getProperty("storeFile"))
                storePassword = releaseKey.getProperty("storePassword")
                keyAlias = releaseKey.getProperty("keyAlias")
                keyPassword = releaseKey.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        // The APK to install: R8 shrinks and optimizes the app's code (the debug build carries
        // it all unshrunk), signed with the release key (above) for sideloading. JNI entry
        // points (native methods) are kept by the default rules.
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.getByName(if (releaseKey.isEmpty()) "debug" else "release")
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
