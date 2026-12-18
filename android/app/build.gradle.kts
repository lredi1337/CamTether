import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.camtether.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.camtether.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
    }

    // Ключ релиза вне репозитория: файл из CAMTETHER_SIGNING или ~/.camtether-signing/keystore.properties
    // (storeFile, storePassword, keyAlias, keyPassword). Без него релиз не собирается: APK с отладочной
    // подписью не встанет поверх настоящего. Для проверки можно разрешить явно: -PallowDebugSigning
    val signingFile = (System.getenv("CAMTETHER_SIGNING")?.let { file(it) }
        ?: File(System.getProperty("user.home"), ".camtether-signing/keystore.properties"))
    val releaseSigning = if (signingFile.isFile) {
        val p = Properties().apply { signingFile.inputStream().use { load(it) } }
        signingConfigs.create("release") {
            storeFile = file(p.getProperty("storeFile"))
            storePassword = p.getProperty("storePassword")
            keyAlias = p.getProperty("keyAlias")
            keyPassword = p.getProperty("keyPassword")
        }
    } else null

    buildTypes {
        release {
            // R8: меньше APK и без лишнего кода. Правила — proguard-rules.pro
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = releaseSigning
                ?: if (project.hasProperty("allowDebugSigning")) signingConfigs.getByName("debug") else null
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true // версия приложения в hello (BuildConfig.VERSION_NAME)
    }
}

// релиз без ключа — ошибка, а не тихая отладочная подпись
gradle.taskGraph.whenReady {
    val wantsRelease = allTasks.any { it.project == project && it.name.contains("Release") && (it.name.startsWith("assemble") || it.name.startsWith("bundle") || it.name.startsWith("package")) }
    if (wantsRelease && android.buildTypes.getByName("release").signingConfig == null)
        throw GradleException("Нет ключа подписи релиза (~/.camtether-signing/keystore.properties или CAMTETHER_SIGNING). Для проверки: -PallowDebugSigning")
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.06.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    // совместимость шифрования с программой на ПК (тестовые векторы), проверка адресов локальной сети
    testImplementation("junit:junit:4.13.2")
}
