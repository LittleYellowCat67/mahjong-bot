plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.mujie.jellybot"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.mujie.jellybot"
        minSdk = 26
        targetSdk = 34
        versionCode = 133
        versionName = "2.32"
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    signingConfigs {
        create("rel") {
            storeFile = file("../jellybot.jks")
            storePassword = "jellybot"
            keyAlias = "jellybot"
            keyPassword = "jellybot"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("rel")
        }
        debug { signingConfig = signingConfigs.getByName("rel") }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    testOptions { unitTests.all { it.systemProperty("cloth", System.getProperty("cloth") ?: "") } }
    testOptions { unitTests.all { it.systemProperty("adshots", System.getProperty("adshots") ?: "") } }
    testOptions { unitTests.all { it.systemProperty("shots", System.getProperty("shots") ?: "") } }
    testOptions { unitTests.all { it.systemProperty("shots2", System.getProperty("shots2") ?: "") } }
    testOptions { unitTests.all { it.systemProperty("replay", System.getProperty("replay") ?: ""); it.systemProperty("incident", System.getProperty("incident") ?: ""); it.maxHeapSize = "3g" } }
    testOptions { unitTests.all { it.systemProperty("shared", System.getProperty("shared") ?: "") } }
    testOptions { unitTests.all { it.systemProperty("board", System.getProperty("board") ?: "") } }
    testOptions { unitTests.all { it.systemProperty("lost", System.getProperty("lost") ?: "") } }
    testOptions { unitTests.all { it.systemProperty("seeds", System.getProperty("seeds") ?: "") } }
    testOptions { unitTests.all { it.systemProperty("solveMs", System.getProperty("solveMs") ?: "") } }
    testOptions { unitTests.all { it.systemProperty("replay", System.getProperty("replay") ?: "") } }
    testOptions { unitTests.all { it.systemProperty("revive", System.getProperty("revive") ?: "") } }
    testOptions { unitTests.all { it.systemProperty("rainbow", System.getProperty("rainbow") ?: "") } }
    testOptions { unitTests.all { it.systemProperty("mask", System.getProperty("mask") ?: "") } }
    testOptions { unitTests.all { it.systemProperty("expectOy", System.getProperty("expectOy") ?: "") } }
    testOptions { unitTests.all { it.systemProperty("expectRows", System.getProperty("expectRows") ?: "") } }
    testOptions { unitTests.all { it.systemProperty("seat", System.getProperty("seat") ?: "") } }
    testOptions { unitTests.all { it.systemProperty("ab", System.getProperty("ab") ?: "") } }
    testOptions { unitTests.all { it.systemProperty("follow", System.getProperty("follow") ?: "") } }
    testOptions { unitTests.all { it.systemProperty("net", System.getProperty("net") ?: "") } }
    // v2.32: ClawReplayTest (tools/claw_replay_prep.py + tools/claw_truth.py output)
    testOptions { unitTests.all { it.systemProperty("clawReplay", System.getProperty("clawReplay") ?: ""); it.systemProperty("clawTruth", System.getProperty("clawTruth") ?: "") } }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.8.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20231013")   // v2.08: real org.json for JVM tests (LevelMemory replay)
}
