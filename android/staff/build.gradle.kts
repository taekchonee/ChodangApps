import groovy.json.JsonSlurper

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

fun gitCount(): Int = runCatching {
    val repo = rootDir.parentFile
    val path = projectDir.relativeTo(repo).invariantSeparatorsPath
    ProcessBuilder("git", "rev-list", "--count", "HEAD", "--", path).directory(repo).start()
        .inputStream.bufferedReader().readText().trim().toInt()
}.getOrDefault(0)

fun readJsonMap(f: java.io.File): Map<String, Any?> = runCatching {
    if (!f.exists()) emptyMap()
    else @Suppress("UNCHECKED_CAST") (JsonSlurper().parse(f, "UTF-8") as? Map<String, Any?>).orEmpty()
}.getOrDefault(emptyMap())

fun quoteJava(v: Any?): String =
    "\"" + (v?.toString() ?: "").replace("\\", "\\\\").replace("\"", "\\\"") + "\""

val baljuLocal = readJsonMap(rootProject.file("../balju-agent/config.local.json"))
val baljuBase = readJsonMap(rootProject.file("../balju-agent/config.json"))

android {
    namespace = "com.chodang.staff"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.chodang.staff"
        minSdk = 24
        targetSdk = 34
        versionCode = 100 + gitCount()
        versionName = "1.${100 + gitCount()}"

        buildConfigField("String", "BALJU_WEB_APP_URL", quoteJava(baljuLocal["webAppUrl"] ?: baljuBase["webAppUrl"]))
        buildConfigField("String", "BALJU_TOKEN", quoteJava(baljuLocal["token"] ?: baljuBase["token"]))
        buildConfigField("String", "BALJU_RECIPIENT", quoteJava(baljuLocal["recipient"] ?: baljuBase["recipient"]))
        buildConfigField("String", "BALJU_STORE_NAME", quoteJava(baljuBase["storeName"] ?: "초당예반"))
    }

    buildFeatures {
        buildConfig = true
    }

    sourceSets["main"].assets.srcDirs("src/main/assets", "../../config")

    signingConfigs {
        create("shared") {
            storeFile = file("../keystore/shared-debug.jks")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }
    buildTypes {
        getByName("debug") { signingConfig = signingConfigs.getByName("shared") }
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("shared")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}
