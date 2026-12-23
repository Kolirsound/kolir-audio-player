plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.kolir.player"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.kolir.player"
        minSdk = 24
        targetSdk = 34
        // В CI номер версии растёт с каждой сборкой, поэтому новый APK всегда ставится поверх старого
        versionCode = (System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 0) + 100
        versionName = "1.5"
    }

    signingConfigs {
        // Постоянный ключ отладочной подписи: раньше каждая сборка в CI получала новый ключ,
        // и Android отказывался ставить её поверх уже установленной («приложение не установлено»).
        // Ключ только для тестовых сборок; для Google Play нужен отдельный ключ релиза.
        getByName("debug") {
            storeFile = file("kolir-debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        // android.util.Log в юнит-тестах возвращает значения по умолчанию вместо исключения
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    val media3 = "1.8.1"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    implementation("androidx.media3:media3-session:$media3")

    testImplementation("junit:junit:4.13.2")
    // Проверка PlaybackService целиком: обрыв потока, блокировка сна, пауза во время переподключения
    testImplementation("org.robolectric:robolectric:4.14.1")
    // Настоящий org.json для тестов: в android.jar только заглушки
    testImplementation("org.json:json:20240303")
}
