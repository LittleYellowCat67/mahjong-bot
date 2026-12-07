plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "tw.mj.bot"
    compileSdk = 34
    defaultConfig {
        applicationId = "tw.mj.bot"
        minSdk = 30
        targetSdk = 34
        versionCode = 17
        versionName = "2.10"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    // 單元測試（JVM）：辨識／規劃的回歸測試直接讀 src/test/resources 的實機截圖。
    // 重播整份 log：./gradlew :app:testDebugUnitTest --tests '*ReplayLogTest*' -Dreplay=<解壓縮的 log 資料夾>
    testOptions {
        unitTests.all {
            it.systemProperty("replay", System.getProperty("replay") ?: "")
            // 工具類測試的參數（-D 加在 gradlew 指令上）：只有有給的才傳進測試 JVM
            for (k in listOf("bankLogs", "bankOut", "simSessions", "simAttempts", "simDeal", "auditLogs")) System.getProperty(k)?.let { v -> it.systemProperty(k, v) }
            it.maxHeapSize = "2g"
        }
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
