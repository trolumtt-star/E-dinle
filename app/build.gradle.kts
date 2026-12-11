plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// GitHub her derlemede numarayı bir artırır; uygulama içi güncelleme buna bakar.
val runNumber = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
// Sabit imza anahtarı (GitHub secret'tan gelir). Yoksa geçici debug anahtarı kullanılır.
val ks = file("esdinle.jks")
val ksPass = System.getenv("KEYSTORE_PASS") ?: ""

android {
    namespace = "com.esdinle.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.esdinle.app"
        minSdk = 24
        targetSdk = 34
        versionCode = runNumber
        versionName = "1.0.$runNumber"
    }

    signingConfigs {
        if (ks.exists() && ksPass.isNotEmpty()) {
            create("sabit") {
                storeFile = ks
                storePassword = ksPass
                keyAlias = "esdinle"
                keyPassword = ksPass
            }
        }
    }

    buildTypes {
        debug {
            signingConfigs.findByName("sabit")?.let { signingConfig = it }
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("sabit") ?: signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    lint { abortOnError = false; checkReleaseBuilds = false }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
}
