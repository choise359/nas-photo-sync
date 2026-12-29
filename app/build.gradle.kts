plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.nasphotosync"
    compileSdk = 36

    defaultConfig {
        // Платформа: phone или tv — см. productFlavors
        applicationId = "app.nasphotosync"
        minSdk = 30          // Android 11+
        targetSdk = 36       // требование Google Play с 31.08.2026
        versionCode = 55
        versionName = "1.6.1"
        // Проверка обновления на эмуляторе: собрать «старую» версию
        (findProperty("testVersionCode") as String?)?.let { versionCode = it.toInt() }
    }

    buildFeatures {
        buildConfig = true
        viewBinding = true
    }

    // Три варианта сборки: из GitHub (с проверкой обновлений), для RuStore и для Google Play.
    // В Google Play ссылки на донаты запрещены правилами, поэтому там их нет.
    flavorDimensions += listOf("store", "platform")
    productFlavors {
        // Телефоны: получатель, источник, режим «Файлы», отправка на ТВ
        create("phone") {
            dimension = "platform"
            // Файл в релизе GitHub, который качает проверка обновлений
            buildConfigField("String", "APK_NAME", "\"SyncFile.apk\"")
            buildConfigField("boolean", "IS_TV", "false")
        }
        // Android TV (в т.ч. Яндекс ТВ): постоянный приём файлов с телефона
        create("tv") {
            dimension = "platform"
            buildConfigField("String", "APK_NAME", "\"SyncFile-TV.apk\"")
            buildConfigField("boolean", "IS_TV", "true")
            minSdk = 28      // Android 9+: на многих телевизорах старый Android
            // Свой идентификатор: ТВ-сборка не может по ошибке заменить телефонную
            applicationIdSuffix = ".tv"
        }
        create("github") {
            dimension = "store"
            buildConfigField("boolean", "GITHUB_UPDATES", "true")
            buildConfigField("boolean", "DONATIONS", "true")
        }
        create("rustore") {
            dimension = "store"
            buildConfigField("boolean", "GITHUB_UPDATES", "false")
            buildConfigField("boolean", "DONATIONS", "true")
        }
        create("play") {
            dimension = "store"
            buildConfigField("boolean", "GITHUB_UPDATES", "false")
            buildConfigField("boolean", "DONATIONS", "false")
        }
    }

    // Ключ подписи берётся из секретов GitHub (переменные окружения в сборке).
    // Если секретов нет — подписываем старым отладочным ключом, как раньше.
    val releaseKeystore = System.getenv("SIGNING_KEYSTORE_PATH")
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        create("release") {
            if (releaseKeystore != null && file(releaseKeystore).exists()) {
                storeFile = file(releaseKeystore)
                storePassword = System.getenv("SIGNING_STORE_PASSWORD")
                keyAlias = System.getenv("SIGNING_KEY_ALIAS")
                keyPassword = System.getenv("SIGNING_KEY_PASSWORD")
            } else {
                storeFile = file("debug.keystore")
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("debug")
        }
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/*.SF",
                "META-INF/*.DSA",
                "META-INF/*.RSA",
                "META-INF/INDEX.LIST",
            )
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-livedata-ktx:2.8.7")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("androidx.security:security-crypto:1.0.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // SMB2/3 клиент
    implementation("com.hierynomus:smbj:0.13.0")

    // Маленький HTTP-сервер для режима «Источник» (Pixel 8)
    implementation("org.nanohttpd:nanohttpd:2.3.1")

    // Список общих папок NAS (SRVSVC через SMB) и запись в выбранную папку телефона
    implementation("com.rapid7.client:dcerpc:0.12.13")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
}
