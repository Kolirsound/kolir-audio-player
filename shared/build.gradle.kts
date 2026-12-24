plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

// Общее ядро KOLIR: DSP эквалайзера, пресеты, профили устройств, ключи выходов.
// Без Media3 и без UI: используется плеером и отдельным приложением KOLIR EQ.
android {
    namespace = "com.kolir.shared"
    compileSdk = 35

    defaultConfig {
        minSdk = 24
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
    // Процессор эквалайзера встраивается в ExoPlayer: нужны только общие классы Media3, не плеер целиком
    api("androidx.media3:media3-common:1.8.1")
}
