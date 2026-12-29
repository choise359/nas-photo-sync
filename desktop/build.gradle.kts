import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    kotlin("jvm") version "2.1.21"
    id("org.jetbrains.compose") version "1.8.2"
    id("org.jetbrains.kotlin.plugin.compose") version "2.1.21"
}

// Версия совпадает с Android-приложением
val appVersion = (findProperty("appVer") as String?) ?: "1.5.4"

dependencies {
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.8.1")
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    implementation("org.jmdns:jmdns:3.6.1")
    implementation("org.json:json:20240303")
    implementation("org.slf4j:slf4j-nop:2.0.13")
    testImplementation(kotlin("test"))
}

kotlin {
    jvmToolchain(17)
}

tasks.test {
    useJUnitPlatform()
    testLogging { events("passed", "failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

compose.desktop {
    application {
        mainClass = "app.syncfile.desktop.MainKt"
        jvmArgs += listOf("-Dfile.encoding=UTF-8", "-Dsyncfile.version=$appVersion")
        nativeDistributions {
            targetFormats(TargetFormat.Exe, TargetFormat.Msi)
            packageName = "SyncFile"
            packageVersion = appVersion
            // Windows показывает это имя в уведомлениях; установщик портит кириллицу, поэтому латиница
            description = "SyncFile"
            vendor = "AndyLap"
            modules("java.net.http", "jdk.crypto.ec")
            windows {
                iconFile.set(project.file("icons/syncfile.ico"))
                menuGroup = "SyncFile"
                shortcut = true
                menu = true
                perUserInstall = true
                dirChooser = false
                // Постоянный идентификатор: новая версия ставится поверх старой
                upgradeUuid = "6f1f7c9e-3c3a-4a51-9c0f-2a7b8f5d4e21"
            }
        }
    }
}
