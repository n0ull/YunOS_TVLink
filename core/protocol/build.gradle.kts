plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kmp.library)
}

kotlin {
    android {
        namespace = "app.tvlink.protocol"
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
                implementation(libs.kotlinx.serialization.json)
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
