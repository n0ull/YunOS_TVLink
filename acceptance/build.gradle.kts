plugins {
    kotlin("multiplatform")
    id("com.android.kotlin.multiplatform.library")
}

kotlin {
    android {
        namespace = "app.tvlink.acceptance"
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
        // Acceptance networking lives only in androidHostTest; the module depends
        // solely on the product contract assembly in :application.
        getByName("androidMain").apply {
            dependsOn(getByName("commonMain"))
            dependencies {
                implementation(project(":application"))
            }
        }
        getByName("androidHostTest").apply {
            dependencies {
                implementation(kotlin("test"))
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
            }
        }
    }
}
