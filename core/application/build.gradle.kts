plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kmp.library)
}

kotlin {
    android {
        namespace = "app.tvlink.app"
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
                api(libs.kotlinx.coroutines.core)
                implementation(project(":connection"))
                implementation(project(":protocol"))
                implementation(libs.kotlinx.serialization.json)
            }
        }
        getByName("androidMain").dependsOn(getByName("commonMain"))
        getByName("commonTest").apply {
            dependencies {
                implementation(kotlin("test"))
                implementation(libs.kotlinx.coroutines.test)
            }
        }
        getByName("androidHostTest").dependsOn(getByName("commonTest"))
    }
}
