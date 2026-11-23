import dev.detekt.gradle.Detekt

plugins {
    kotlin("multiplatform")
    kotlin("plugin.compose")
    kotlin("plugin.serialization")
    id("com.android.kotlin.multiplatform.library")
    id("org.jetbrains.compose")
}

kotlin {
    android {
        namespace = "app.tvlink.shared"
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
    }
    jvm("desktop")

    sourceSets {
        // Socket, protocol and Compose code share this JVM-only source set.
        val jvmCommonMain =
            create("jvmCommonMain") {
                dependsOn(commonMain.get())
                dependencies {
                    api(project(":connection"))
                    api(project(":cast"))
                    api(project(":discovery"))
                    api(project(":remote"))
                    api(project(":idc-business"))
                    api(project(":application"))
                    implementation(project(":coordination"))
                    implementation("org.jetbrains.compose.runtime:runtime:1.12.2")
                    implementation("org.jetbrains.compose.foundation:foundation:1.12.2")
                    implementation("org.jetbrains.compose.material3:material3:1.12.0-alpha03")
                    implementation("org.jetbrains.compose.ui:ui:1.12.2")
                    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
                    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
                    implementation("org.jetbrains.androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
                    implementation("androidx.lifecycle:lifecycle-viewmodel:2.11.1")
                    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")
                }
            }
        getByName("androidMain").apply {
            dependsOn(jvmCommonMain)
            dependencies {
                implementation(project(":provisioning"))
                implementation("androidx.activity:activity-compose:1.13.0")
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

dependencies {
    add("desktopTestImplementation", testFixtures(project(":connection")))
}

val detektEngine = configurations.named("detekt")
val detektEnvironmentSource = rootProject.layout.projectDirectory.file("gradle/detekt/EnvironmentFacade.kt")
val detektEnvironmentJar = layout.buildDirectory.file("detekt/kmp-environment.jar")

val compileDetektKmpEnvironment =
    tasks.register<JavaExec>("compileDetektKmpEnvironment") {
        classpath(configurations.named("kotlinCompilerClasspath"))
        mainClass.set("org.jetbrains.kotlin.cli.jvm.K2JVMCompiler")
        inputs.file(detektEnvironmentSource)
        inputs.files(detektEngine)
        outputs.file(detektEnvironmentJar)
        argumentProviders.add {
            listOf(
                "-no-stdlib",
                "-no-reflect",
                "-jvm-target",
                "17",
                "-classpath",
                detektEngine.get().asPath,
                "-d",
                detektEnvironmentJar.get().asFile.absolutePath,
                detektEnvironmentSource.asFile.absolutePath,
            )
        }
        doFirst {
            val destination = detektEnvironmentJar.get().asFile
            destination.parentFile.mkdirs()
        }
    }

// Detekt 2.0.0-alpha.6 flattens these source sets into one analysis module. See detekt/detekt#9602.
tasks.withType<Detekt>().matching { it.name in setOf("detektMainAndroid", "detektMainDesktop") }.configureEach {
    detektClasspath.setFrom(files(compileDetektKmpEnvironment), detektEngine)
}
