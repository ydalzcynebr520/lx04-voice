plugins {
    id("com.android.application")
}

val daaiKeystoreFile = providers.gradleProperty("DAAI_KEYSTORE_FILE")
    .orElse(System.getenv("DAAI_KEYSTORE_FILE") ?: "").get()
val daaiKeystorePassword = providers.gradleProperty("DAAI_KEYSTORE_PASSWORD")
    .orElse(System.getenv("DAAI_KEYSTORE_PASSWORD") ?: "").get()
val daaiKeyAlias = providers.gradleProperty("DAAI_KEY_ALIAS")
    .orElse(System.getenv("DAAI_KEY_ALIAS") ?: "").get()
val daaiKeyPassword = providers.gradleProperty("DAAI_KEY_PASSWORD")
    .orElse(System.getenv("DAAI_KEY_PASSWORD") ?: "").get()
val releaseRequested = gradle.startParameter.taskNames.any { it.contains("release", ignoreCase = true) }
if (releaseRequested && listOf(daaiKeystoreFile, daaiKeystorePassword, daaiKeyAlias, daaiKeyPassword).any { it.isBlank() }) {
    error("Release signing requires DAAI_KEYSTORE_FILE, DAAI_KEYSTORE_PASSWORD, DAAI_KEY_ALIAS and DAAI_KEY_PASSWORD")
}

android {
    namespace = "com.lx04.ai"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.lx04.ai"
        minSdk = 27
        targetSdk = 27
        versionCode = 10000
        versionName = "1.0.0"
        ndk {
            abiFilters.add("armeabi-v7a")
        }
    }

    signingConfigs {
        create("rel") {
            if (daaiKeystoreFile.isNotBlank()) storeFile = file(daaiKeystoreFile)
            storePassword = daaiKeystorePassword
            keyAlias = daaiKeyAlias
            keyPassword = daaiKeyPassword
        }
    }

    buildTypes {
        debug { }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("rel")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    buildFeatures {
        buildConfig = true
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}
