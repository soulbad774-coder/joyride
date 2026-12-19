plugins { id("com.android.application") }

android {
    namespace = "inc.fun.joyride"
    compileSdk = 36
    // F-Droid requires the APK signature block to omit Play dependency metadata.
    dependenciesInfo { includeInApk = false }
    // Package native libraries unchanged so builds match with or without the NDK.
    packaging.jniLibs.keepDebugSymbols += "**/*.so"
    defaultConfig {
        applicationId = "com.ruhullah.jarvis"
        minSdk = 33
        targetSdk = 36
        versionCode = 26
        versionName = "1.0.0"
        ndk { abiFilters += "arm64-v8a" }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    sourceSets.named("main") {
        java.directories.add("../kernel/service/src")
        kotlin.directories.add("../kernel/service/src")
        assets.directories.add("../kernel/runtime")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    val releaseStore = providers.environmentVariable("JARVIS_KEYSTORE_PATH").orNull
    if (releaseStore != null) {
        signingConfigs.create("jarvisRelease") {
            storeFile = file(releaseStore)
            storePassword = providers.environmentVariable("JARVIS_KEYSTORE_PASSWORD").get()
            keyAlias = providers.environmentVariable("JARVIS_KEY_ALIAS").get()
            keyPassword = providers.environmentVariable("JARVIS_KEY_PASSWORD").get()
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (releaseStore != null) signingConfig = signingConfigs.getByName("jarvisRelease")
        }
        debug { applicationIdSuffix = ".debug" }
    }
}

dependencies {
    implementation("androidx.activity:activity:1.13.0")
    implementation("io.github.dokar3:quickjs-kt-android:1.0.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("io.github.webrtc-sdk:android:150.7871.10")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
}
