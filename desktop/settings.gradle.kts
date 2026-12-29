// Приложение SyncFile для Windows (отдельный проект Gradle, собирается командой ../gradlew -p desktop)
pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
        google()
    }
}
dependencyResolutionManagement {
    repositories {
        mavenCentral()
        google()
    }
}
rootProject.name = "SyncFileDesktop"
