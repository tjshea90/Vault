import java.util.Properties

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

    // The permanent release key is kept in this repository (Tj's choice, 2026-12-16; public since 2026-12-29), so every
    // build from CI or a local checkout signs the same way and updates install over each other.
    val ks = rootProject.file("signing/vault-release.jks")
    val ksProps = Properties().apply {
        rootProject.file("signing/keystore.properties").takeIf { it.isFile }?.inputStream()?.use { load(it) }
    }
    signingConfigs {
        if (ks.isFile && ksProps.getProperty("storePassword") != null) {
            create("release") {
                storeFile = ks
                storePassword = ksProps.getProperty("storePassword")
                keyAlias = ksProps.getProperty("keyAlias")
                keyPassword = ksProps.getProperty("keyPassword")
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
    // Only to check Vault's own encryption against two well-known libraries; nothing of them is in the APK.
    testImplementation("com.google.crypto.tink:tink:1.18.0")
    testImplementation("org.bouncycastle:bcprov-jdk18on:1.82")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
