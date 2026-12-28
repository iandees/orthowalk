plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "org.orthowalk"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.mapki.orthowalk"
        minSdk = 30
        targetSdk = 36
        versionCode = System.getenv("VERSION_CODE")?.toInt() ?: 1
        versionName = System.getenv("VERSION_NAME") ?: "0.1"
        ndk { abiFilters += "arm64-v8a" } // OpenCV is large; every ARCore phone worth using is 64-bit.
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    // Set by the release workflow. Without it, release APKs are left unsigned.
    System.getenv("KEYSTORE_FILE")?.let { path ->
        val release = signingConfigs.create("release") {
            storeFile = file(path)
            storePassword = System.getenv("KEYSTORE_PASSWORD")
            keyAlias = "orthowalk"
            keyPassword = System.getenv("KEYSTORE_PASSWORD")
        }
        buildTypes.getByName("release") { signingConfig = release }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin { compilerOptions { jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17 } }

dependencies {
    implementation("com.google.ar:core:1.58.0")
    implementation("org.opencv:opencv:4.12.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
