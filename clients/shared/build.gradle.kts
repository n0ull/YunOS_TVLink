plugins {
    kotlin("multiplatform")
    kotlin("plugin.compose")
    kotlin("plugin.serialization")
    id("com.android.library")
    id("org.jetbrains.compose")
}

kotlin {
    androidTarget {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
        }
    }
    jvm("desktop")

    sourceSets {
        // Socket, protocol and Compose code share this JVM-only source set.
        val jvmCommonMain by creating {
            dependsOn(commonMain.get())
            dependencies {
                api(project(":connection"))
                api(project(":cast"))
                api(project(":discovery"))
                api(project(":remote"))
                api(project(":idc-business"))
                api(project(":application"))
                implementation(project(":coordination"))
                implementation(compose.runtime)
                implementation(compose.foundation)
                implementation(compose.material3)
                implementation(compose.ui)
                implementation(compose.components.resources)
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
                implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
                implementation("androidx.lifecycle:lifecycle-viewmodel:2.8.7")
                implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
            }
        }
        getByName("androidMain").apply {
            dependsOn(jvmCommonMain)
            dependencies {
                implementation(project(":provisioning"))
                implementation("androidx.activity:activity-compose:1.10.1")
            }
        }
        getByName("desktopMain").dependsOn(jvmCommonMain)
        getByName("desktopTest") {
            dependencies {
                implementation(kotlin("test"))
            }
        }
    }
}

android {
    namespace = "app.tvlink.shared"
    compileSdk = 36
    buildToolsVersion = "36.0.0"
    defaultConfig {
        minSdk = 21
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    add("desktopTestImplementation", testFixtures(project(":connection")))
}
