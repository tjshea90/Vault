import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Vault: a light, private file vault for Tj's Android 10 Go tablet (MT8168, 32-bit, 2 GB).
// No libraries in the APK at all (framework views only), so it starts fast and stays tiny. No native code,
// so the one APK runs on armeabi-v7a as it is.
android {
    namespace = "com.tjshea.vault"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.tjshea.vault"
        minSdk = 29
        targetSdk = 36
        versionCode = (findProperty("versionCode") as String?)?.toInt() ?: 1
        versionName = (findProperty("versionName") as String?) ?: "1.0.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        resourceConfigurations += listOf("en")
    }

    // The release key lives only in GitHub Actions secrets (never in the repository). Without it (a local
    // build), the release build is signed with the debug key so it still installs for testing.
    val ksPath = System.getenv("VAULT_KEYSTORE")
    signingConfigs {
        if (ksPath != null && file(ksPath).isFile) {
            create("release") {
                storeFile = file(ksPath)
                storePassword = System.getenv("VAULT_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("VAULT_KEY_ALIAS")
                keyPassword = System.getenv("VAULT_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources.excludes += listOf("/META-INF/*.version", "/META-INF/*.kotlin_module", "kotlin/**", "DebugProbesKt.bin")
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    testOptions {
        unitTests.all { it.systemProperty("vault.fixtureDir", layout.buildDirectory.dir("fixture").get().asFile.path) }
    }
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
