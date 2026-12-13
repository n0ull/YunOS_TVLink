plugins {
    kotlin("multiplatform")
    id("com.android.kotlin.multiplatform.library")
}

kotlin {
    android {
        namespace = "app.tvlink.link"
        compileSdk {
            version =
                release(37) {
                    minorApiLevel = 2
                }
        }
        buildToolsVersion = "37.0.0"
        minSdk = 23
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
        }
        withHostTest {}
    }

    sourceSets {
        getByName("commonMain").apply {
            dependencies {
                implementation(project(":protocol"))
                api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
            }
        }
        getByName("androidMain").dependsOn(getByName("commonMain"))
        getByName("commonTest").apply {
            dependencies {
                implementation(kotlin("test"))
            }
        }
        getByName("androidHostTest").dependsOn(getByName("commonTest"))
    }
}
