plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// KOLIR EQ: отдельное приложение с тем же эквалайзером, что в плеере (модуль :shared).
// Играет файлы с телефона; захват звука других приложений здесь не используется.
android {
    namespace = "com.kolir.eq"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.kolir.eq"
        minSdk = 24
        targetSdk = 34
        versionCode = (System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 0) + 100
        versionName = "0.2"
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
        debug {
            // Эту сборку ставят на телефон. С отладочным флагом Android не компилирует приложение заранее
            // и не встраивает вызовы: эквалайзер тратил вдвое больше процессора, и на слабом телефоне звук
            // заикался. Подпись прежняя, обновления ставятся поверх. Для отладчика временно поставьте true.
            isDebuggable = false
        }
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
        unitTests.isIncludeAndroidResources = true
    }
}

// Образы Android для Robolectric через кэш Gradle, как в :app. Версии менять вместе с Robolectric.
val robolectricAndroid = listOf("14-robolectric-10818077-i7", "15-robolectric-12650502-i7").map {
    configurations.detachedConfiguration(dependencies.create("org.robolectric:android-all-instrumented:$it"))
        .apply { isTransitive = false }
}
val robolectricJars = layout.buildDirectory.dir("robolectric")
val copyRobolectricAndroid by tasks.registering(Copy::class) {
    from(robolectricAndroid)
    into(robolectricJars)
}
tasks.withType<Test>().configureEach {
    dependsOn(copyRobolectricAndroid)
    systemProperty("robolectric.offline", "true")
    systemProperty("robolectric.dependency.dir", robolectricJars.get().asFile.path)
}

dependencies {
    implementation(project(":shared"))
    implementation("androidx.media3:media3-exoplayer:1.8.1")
    implementation("androidx.media3:media3-session:1.8.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
}
