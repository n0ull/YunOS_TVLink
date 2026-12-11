plugins {
    kotlin("plugin.compose")
    id("com.android.application")
}

android {
    namespace = "app.tvlink"
    compileSdk {
        version =
            release(37) {
                minorApiLevel = 2
            }
    }
    buildToolsVersion = "37.0.0"
    defaultConfig {
        applicationId = "app.tvlink"
        minSdk = 23
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
    }
    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
    }
}

// Lint check classpaths run without an explicit Kotlin platform, so KMP redirector
// modules (e.g. AndroidX material3) resolve to their desktop variants, which are not
// part of the offline cache. Pin the lint classpaths to the Android variant instead.
configurations.matching { it.name.contains("LintChecksClasspath") }.configureEach {
    attributes.attribute(
        Attribute.of(
            "org.jetbrains.kotlin.platform.type",
            org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType::class.java,
        ),
        org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType.androidJvm,
    )
}

dependencies {
    implementation(project(":application"))
    implementation("androidx.core:core:1.18.0")
    implementation("androidx.compose.runtime:runtime:1.8.0")
    implementation("androidx.compose.foundation:foundation:1.8.0")
    implementation("androidx.compose.material3:material3:1.3.2")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")
    testImplementation(kotlin("test-junit"))
}
