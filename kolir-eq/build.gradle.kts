plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// KOLIR EQ: отдельное приложение с тем же эквалайзером, что в плеере (модуль :shared).
// Первая версия играет файлы с телефона; захват звука других приложений здесь не используется.
android {
    namespace = "com.kolir.eq"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.kolir.eq"
        minSdk = 24
        targetSdk = 34
        versionCode = (System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 0) + 100
        versionName = "0.1"
    }

    signingConfigs {
        // Тот же постоянный отладочный ключ, что у плеера, чтобы обновления ставились без удаления
        getByName("debug") {
            storeFile = file("../app/kolir-debug.keystore")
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
}

dependencies {
    implementation(project(":shared"))
    implementation("androidx.media3:media3-exoplayer:1.8.1")
}
