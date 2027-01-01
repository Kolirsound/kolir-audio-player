plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

// Общее ядро KOLIR: DSP эквалайзера, пресеты, профили устройств, ключи выходов, ровный звук в Bluetooth.
// Без UI: используется плеером и отдельным приложением KOLIR EQ.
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
    api("androidx.media3:media3-common:1.8.1")
    // Звуковой выход ExoPlayer: запас звука и продолжение после обрыва Bluetooth одинаковы в обоих приложениях
    implementation("androidx.media3:media3-exoplayer:1.8.1")
}
