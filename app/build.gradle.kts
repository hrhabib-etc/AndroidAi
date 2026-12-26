import java.io.FileInputStream
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Version can be injected by CI (release workflow) without editing files:
//   ./gradlew assembleDebug -PversionName=1.2.3 -PversionCode=10203
val injectedVersionName = findProperty("versionName")?.toString()
val injectedVersionCode = findProperty("versionCode")?.toString()?.toIntOrNull()

// Optional release signing: if keystore.properties exists in the project
// root (CI creates it from GitHub secrets; locally you can create it by
// hand), the release build is signed with it. Without it, :app:assembleRelease
// is unsigned and the release workflow publishes the debug APK instead.
// keystore.properties format:
//   storeFile=/absolute/path/to/keystore.jks
//   storePassword=...
//   keyAlias=...
//   keyPassword=...
val keystoreProps = Properties()
val keystorePropsFile = rootProject.file("keystore.properties")
val releaseSigningEnabled = keystorePropsFile.exists()
if (releaseSigningEnabled) {
    keystoreProps.load(FileInputStream(keystorePropsFile))
}

android {
    namespace = "com.hrhabib.androidai"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.hrhabib.androidai"
        minSdk = 26
        targetSdk = 34
        versionCode = injectedVersionCode ?: 1
        versionName = injectedVersionName ?: "1.0.0"

        // Phones are arm64 today; x86_64 keeps the emulator working.
        // No arm-v7a: modern GGUF quants/llama.cpp kernels target 64-bit.
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    if (releaseSigningEnabled) {
        signingConfigs {
            create("release") {
                storeFile = file(keystoreProps.getProperty("storeFile") ?: "androidai-release.keystore")
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            if (releaseSigningEnabled) {
                signingConfig = signingConfigs.getByName("release")
            }
            // Kept off on purpose for v1: shrinking must never break the
            // JNI bridge. Enable later with the rules in proguard-rules.pro.
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    // Native bridge. CMakeLists.txt builds the REAL llama.cpp engine when
    // app/src/main/cpp/llama.cpp/ exists, otherwise a tiny stub library
    // with the same JNI surface so the app always builds and runs.
    val buildNative = findProperty("androidai.native")?.toString()?.toBoolean() ?: true
    if (buildNative) {
        externalNativeBuild {
            cmake {
                path = file("src/main/cpp/CMakeLists.txt")
            }
        }
    }
}

dependencies {
    // No runtime dependencies at all (framework + Kotlin stdlib only).
    // JUnit is used solely for local JVM unit tests of the pure-Kotlin
    // server / JSON / device-profile logic.
    testImplementation("junit:junit:4.13.2")
}
