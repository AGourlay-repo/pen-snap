import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.andrew.pensnap"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.andrew.pensnap"
        minSdk = 26
        targetSdk = 35
        versionCode = 10
        versionName = "10"
    }
    // Signing key and password live outside the public repo (local.properties: pensnap.storePassword=...).
    val signingDirectory = providers.gradleProperty("releaseSigningDirectory").orNull?.let(rootProject::file) ?: rootDir
    val props = Properties().apply {
        signingDirectory.resolve("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
    }
    signingConfigs {
        create("release") {
            storeFile = signingDirectory.resolve("pensnap.keystore")
            storePassword = props.getProperty("pensnap.storePassword")
            keyAlias = "pensnap"
            keyPassword = props.getProperty("pensnap.storePassword")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
