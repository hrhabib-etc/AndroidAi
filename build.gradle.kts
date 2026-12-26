// Top-level build file. Plugin versions are declared here once and
// applied (without versions) in app/build.gradle.kts.
plugins {
    // AGP 8.13.2 + Kotlin 2.4.21 + Gradle 8.13 (see gradle/wrapper).
    // The bump is required by com.google.ai.edge.litertlm:litertlm-android
    // 0.16.1, which ships kotlin-stdlib 2.2.21 metadata / Java 21 class
    // files that older Kotlin compilers cannot read. Build with JDK 21.
    id("com.android.application") version "8.13.2" apply false
    id("org.jetbrains.kotlin.android") version "2.4.21" apply false
}
