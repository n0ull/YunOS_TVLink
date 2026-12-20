import java.util.Properties

plugins {
    kotlin("plugin.compose")
    id("com.android.application")
}

val releaseProperties =
    rootProject
        .file("keystore.properties")
        .takeIf { it.isFile }
        ?: file(System.getProperty("user.home") + "/.android/tvlink-release/keystore.properties")

android {
    namespace = "app.n0ull140.tvlink"
    compileSdk {
        version =
            release(37) {
                minorApiLevel = 2
            }
    }
    buildToolsVersion = "37.0.0"
    defaultConfig {
        applicationId = "app.n0ull140.tvlink"
        minSdk = 23
        targetSdk = 36
        versionCode = 2
        versionName = "1.0.0"
    }
    val localSigning =
        if (releaseProperties.isFile) {
            val properties =
                Properties().apply {
                    releaseProperties.reader(Charsets.UTF_8).use { load(it) }
                }

            fun required(name: String): String =
                properties.getProperty(name)?.takeIf { it.isNotEmpty() }
                    ?: error("Missing $name in $releaseProperties")

            signingConfigs.create("release") {
                storeFile = releaseProperties.parentFile.resolve(required("storeFile"))
                storePassword = required("storePassword")
                keyAlias = required("keyAlias")
                keyPassword = required("keyPassword")
            }
        } else {
            null
        }
    buildTypes {
        release {
            signingConfig = localSigning
            // R8 全模式：压缩、混淆与资源优化。本应用无反射、序列化或 JNI，不需要自定义
            // keep 规则。混淆映射在 outputs/mapping/release/mapping.txt，发布时归档。
            optimization {
                enable = true
            }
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
