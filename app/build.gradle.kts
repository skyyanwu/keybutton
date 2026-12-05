/*
 * 作者：sky言午
 */

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.lite.keybutton"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.lite.keybutton"
        minSdk = 26          // Android 8.0
        targetSdk = 34
        versionCode = 26
        versionName = "1.9.0"
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    // vkbd.so 是可执行文件（非共享库），需解压到 nativeLibraryDir 才能直接运行
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    // Shizuku：系统级按键注入能力（无 Root）
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("dev.rikka.shizuku:aidl:13.1.5")
}
