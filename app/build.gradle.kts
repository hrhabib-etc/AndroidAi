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
    // compileSdk 35 for the Google AI Edge / ML Kit AARs (their
    // manifests/resources may reference API 35); targetSdk stays 34.
    compileSdk = 35

    // Pin the toolchain pieces CI installs, so AGP never goes hunting
    // for a different NDK/build-tools than the runner prepared.
    buildToolsVersion = "35.0.0"
    ndkVersion = "27.0.12077973"

    defaultConfig {
        applicationId = "com.hrhabib.androidai"
        minSdk = 26
        targetSdk = 34
        versionCode = injectedVersionCode ?: 10300
        versionName = injectedVersionName ?: "1.3.0"

        // Phones are arm64 today; x86_64 keeps the emulator working.
        // No arm-v7a: modern GGUF quants/llama.cpp kernels target 64-bit.
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    if (releaseSigningEnabled) {
        signingConfigs {
            create("release") {
                storeFile = file(keystoreProps.getProperty("storeFile") ?: "androidai-release.p12")
                storeType = "PKCS12"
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

    // The Google AARs (ML Kit, LiteRT-LM, MediaPipe) each carry their
    // own LICENSE/NOTICE files and native libs; keep the merge boring:
    // drop duplicate text metadata and prefer one copy of the shared
    // C++ runtime that several AARs ship.
    packaging {
        resources {
            excludes += listOf(
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE",
                "META-INF/LICENSE.txt",
                "META-INF/LICENSE.md",
                "META-INF/NOTICE",
                "META-INF/NOTICE.txt",
                "META-INF/NOTICE.md",
                "META-INF/license.txt",
                "META-INF/notice.txt",
            )
        }
        jniLibs {
            pickFirsts += listOf(
                "lib/arm64-v8a/libc++_shared.so",
                "lib/x86_64/libc++_shared.so",
            )
        }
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

// Kotlin 2.4 removed the old kotlinOptions { jvmTarget = "17" } DSL
// (it is now a compile error); compilerOptions is the replacement.
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    // Google on-device AI stack (all inference stays on the phone):
    //
    //  * ML Kit GenAI Prompt API -> Gemini Nano via the OS-level
    //    AICore service (system-managed model, no file download here).
    //  * LiteRT-LM Android (Google AI Edge) -> .litertlm models on the
    //    bundled LiteRT runtime (CPU/GPU/NPU). Pinned to 0.16.1: the
    //    last line shipping kotlin-stdlib 2.2.21 metadata, readable by
    //    our Kotlin 2.4.21 compiler (0.17+ needs an even newer toolchain).
    //  * MediaPipe Tasks GenAI -> legacy .task LLM Inference bundles.
    //
    // LiteRT note: there is deliberately no separate
    // com.google.ai.edge.litert:litert dependency — the LiteRT runtime
    // ships inside the LiteRT-LM/MediaPipe AARs, which is how the
    // .litertlm/.task models actually execute.
    implementation("com.google.mlkit:genai-prompt:1.0.0")
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.16.1")
    implementation("com.google.mediapipe:tasks-genai:0.10.27")

    // JUnit is used solely for local JVM unit tests of the pure-Kotlin
    // server / JSON / device-profile logic.
    testImplementation("junit:junit:4.13.2")
}
