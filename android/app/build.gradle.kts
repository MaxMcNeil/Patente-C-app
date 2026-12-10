plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "it.patentec.quiz"
    compileSdk = 34
    defaultConfig {
        applicationId = "it.patentec.quiz"
        minSdk = 29
        targetSdk = 34
        versionCode = 17
        versionName = "1.17"
    }
    // Clé fixe : chaque nouvel APK s'installe par-dessus l'ancien (sinon « paquet non valide »)
    signingConfigs {
        create("fixe") {
            storeFile = file("patente.jks")
            storePassword = "patente"
            keyAlias = "patente"
            keyPassword = "patente"
        }
    }
    buildTypes {
        getByName("debug") { signingConfig = signingConfigs.getByName("fixe") }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("net.java.dev.jna:jna:5.13.0@aar")
    implementation("com.alphacephei:vosk-android:0.3.47")
}
