import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "dev.nymph.auto"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.nymph.auto"
        minSdk = 26          // Android 8.0
        targetSdk = 36       // Android 16（预留 17 升级位）
        versionCode = 1
        versionName = "1.0.0"
    }

    // 纯 arm64-v8a：不打包其他 ABI
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a")
            isUniversalApk = false
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = true
    }

    // 16KB 页大小对齐（Android 15+）
    packaging {
        jniLibs.useLegacyPackaging = false
    }
}

dependencies {
    implementation(project(":core"))

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")

    // QuickJS 脚本引擎（arm64 so ~1MB）。坐标可按所用绑定库调整：
    //   implementation("io.github.hi-beaver:quickjs-android:1.0.7")
    // 或自编译 https://github.com/quickjs-ng/quickjs 为 libquickjs.so
    // implementation("com.github.hi-beever:quickjs-kotlin:0.1.1")

    // OCR（ML Kit 中文识别，模型 ~2MB 可按需下载）
    // implementation("com.google.mlkit:text-recognition-chinese:16.0.1")

    testImplementation("junit:junit:4.13.2")
}
