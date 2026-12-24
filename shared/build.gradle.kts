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
