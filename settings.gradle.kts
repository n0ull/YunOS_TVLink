rootProject.name = "TVLink"

pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

val moduleDirs = mapOf(
    ":androidApp" to "clients/android",
    ":protocol" to "core/protocol",
    ":connection" to "core/connection",
    ":application" to "core/application",
    ":acceptance" to "acceptance",
)

for ((projectPath, relativeDir) in moduleDirs) {
    include(projectPath)
    project(projectPath).projectDir = file(relativeDir)
}
