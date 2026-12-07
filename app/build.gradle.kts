plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// The signing key is kept encrypted in the repo (hisab-release.jks.enc).
// GitHub Actions unlocks it with the HISAB_SIGNING_PASSWORD secret, so every
// build is signed with the same key and updates install over the old app
// without wiping Ashfaq's records.
val ksFile = file("hisab-release.jks")
val ksPassword: String? = System.getenv("HISAB_SIGNING_PASSWORD")
val runNumber = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()

android {
    namespace = "pk.hisab.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "pk.hisab.app"
        minSdk = 26
        targetSdk = 34
        versionCode = runNumber
        versionName = "1.0.$runNumber"
    }

    signingConfigs {
        if (ksFile.exists() && !ksPassword.isNullOrEmpty()) {
            create("hisab") {
                storeFile = ksFile
                storePassword = ksPassword
                keyAlias = "hisab"
                keyPassword = ksPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("hisab") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}
