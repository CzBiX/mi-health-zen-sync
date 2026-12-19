plugins {
    alias(libs.plugins.agp.app)
}

android {
    namespace = "io.github.mihealth.zensync"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.mihealth.zensync"
        // Path B (ExtraNotificationManager zen rule sync) only exists on Android 15+ HyperOS.
        minSdk = 35
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles("proguard-rules.pro")
            signingConfig = signingConfigs["debug"]
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    packaging {
        resources {
            merges += "META-INF/xposed/*"
            excludes += "**"
        }
    }
}

dependencies {
    compileOnly(libs.libxposed.api)
}
