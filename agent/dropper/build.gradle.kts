import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "id.nova2.dropper"
    compileSdk = 37

    defaultConfig {
        applicationId = "id.nova2.dropper"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"
    }

    signingConfigs {
        create("release") {
            val ks = file("$rootDir/keystore/release.keystore")
            val props = rootProject.file("keystore/keystore.properties")
            if (ks.exists() && props.exists()) {
                val p = Properties()
                props.inputStream().use { stream -> p.load(stream) }
                storeFile = ks
                storePassword = p.getProperty("storePassword")
                keyAlias = p.getProperty("keyAlias")
                keyPassword = p.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    kotlin {
        jvmToolchain(21)
    }
}
