plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "cn.silverdragon.draarl.poc"
    compileSdk = 36

    defaultConfig {
        applicationId = "cn.silverdragon.draarl.poc"
        minSdk = 21
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0-alpha1"
        buildConfigField("String", "DEFAULT_API_URL", "\"https://ptt.4l2.cn\"")
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    packaging {
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "META-INF/*.kotlin_module"
            )
        }
    }
}

dependencies {
    implementation(libs.concentus)
    testImplementation(libs.junit)
    testImplementation(libs.json)
}
