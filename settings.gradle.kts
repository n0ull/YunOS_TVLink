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
    ":desktopApp" to "clients/desktop",
    ":shared" to "clients/shared",
    ":protocol" to "core/protocol",
    ":coordination" to "core/coordination",
    ":connection" to "core/connection",
    ":application" to "core/application",
    ":discovery" to "features/discovery",
    ":cast" to "features/cast",
    ":remote" to "features/remote",
    ":idc-business" to "features/idc-business",
    ":provisioning" to "features/provisioning",
    ":apps-api" to "features/apps-api",
    ":apps" to "features/apps",
    ":history-api" to "features/history-api",
    ":history" to "features/history",
    ":screenshot-api" to "features/screenshot-api",
    ":screenshot" to "features/screenshot",
    ":acceptance" to "acceptance",
)

for ((projectPath, relativeDir) in moduleDirs) {
    include(projectPath)
    project(projectPath).projectDir = file(relativeDir)
}
