plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.github.carnine"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.github.carnine"
        // MI 4S（Android 10，API 29）也要能装，BLE 走「扫描广播名 → 连接」兼容路径
        minSdk = 29
        targetSdk = 34
        versionCode = 21
        versionName = "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            optimization {
                enable = true
                packageScope = setOf("androidx.**", "kotlin.**", "kotlinx.**")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    implementation(libs.appcompat)
    implementation(libs.material)
    testImplementation(libs.junit)
    androidTestImplementation(libs.espresso.core)
    androidTestImplementation(libs.ext.junit)
}