plugins { kotlin("jvm") }

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11) } }

dependencies {
    // api: the public contract (PlatformServices, TvLinkApp) exposes link types to consumers.
    api(project(":connection"))
    api(project(":protocol"))
    api(project(":apps-api"))
    implementation(project(":apps"))
    api(project(":screenshot-api"))
    api(project(":history-api"))
    implementation(project(":history"))
    implementation(project(":screenshot"))
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    testImplementation(kotlin("test"))
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
}
