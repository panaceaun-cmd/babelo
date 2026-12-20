plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
    namespace = "com.babelo.app"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.babelo.app"; minSdk = 30; targetSdk = 34; versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt(); versionName = "0.1"
        ndk { abiFilters += listOf("arm64-v8a") }
    }
    signingConfigs {
        create("babelo") {   // fixed key => every new APK installs as an UPDATE (keeps settings, permissions, models)
            storeFile = file("babelo.keystore"); storePassword = "babelo123"
            keyAlias = "babelo"; keyPassword = "babelo123"
        }
    }
    buildTypes { getByName("debug") { signingConfig = signingConfigs.getByName("babelo") } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    packaging { jniLibs { useLegacyPackaging = true } }
}
dependencies {
    // sherpa-onnx Android AAR (Whisper STT + Piper TTS, offline): download from its GitHub releases into app/libs
    implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.aar"))))
    implementation("com.google.mlkit:translate:17.0.3")   // offline translation after one-time language-pack download
    implementation("org.apache.commons:commons-compress:1.26.2")   // unpack .tar.bz2 voice archives
    implementation("androidx.core:core:1.13.1")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.1")      // Subtitle Voice
    implementation("androidx.webkit:webkit:1.11.0")             // Subtitle Voice: читалка документов
    implementation("cz.adaptech.tesseract4android:tesseract4android:4.8.0")   // Subtitle Voice: распознавание текста с экрана
    implementation("com.google.mlkit:language-id:17.0.6")   // FileProvider для установки обновления
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.8.1")
}
