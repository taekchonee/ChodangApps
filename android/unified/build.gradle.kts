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

android {
    namespace = "com.chodang.unified"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.chodang.unified"
        minSdk = 24
        targetSdk = 34
        versionCode = 200 + gitCount()
        versionName = "2.${100 + gitCount()}"
    }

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

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
