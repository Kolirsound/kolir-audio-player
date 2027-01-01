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
        // android.util.Log в юнит-тестах возвращает значения по умолчанию вместо исключения
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
    }
}

// Образы Android для Robolectric. Сам Robolectric качает его во время тестов без повторов и без кэша,
// и один отказ Maven Central ронял сборку APK. Через Gradle файлы попадают в кэш CI.
// Android 14 нужен тестам (sdk = 34), Android 15 — самому Robolectric. Версии заданы в Robolectric 4.14.1,
// менять вместе с ним. Отдельный набор на каждый образ, иначе Gradle оставит только новую версию.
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
    val media3 = "1.8.1"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    implementation("androidx.media3:media3-session:$media3")
    implementation(project(":shared"))

    testImplementation("junit:junit:4.13.2")
    // Проверка PlaybackService целиком: обрыв потока, блокировка сна, пауза во время переподключения
    testImplementation("org.robolectric:robolectric:4.14.1")
    // Настоящий org.json для тестов: в android.jar только заглушки
    testImplementation("org.json:json:20240303")
}
