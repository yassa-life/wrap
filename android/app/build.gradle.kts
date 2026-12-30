plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "app.wrap"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        applicationId = "app.wrap"
        minSdk = 31
        targetSdk = 37
        versionCode = 1
        versionName = "0.1"
        ndk { abiFilters += "arm64-v8a" }
    }
    buildTypes {
        release {
            optimization { enable = true }
            // shortcut: signed with this computer's debug key so it installs for testing, use your own upload key before publishing
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    buildFeatures { compose = true; aidl = true }
    packaging { jniLibs { excludes += "**/libiroh*.so" } } // cargo-ndk also copies these; libwrapcore.so already contains them
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.core:core-ktx:1.20.0")
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
    implementation("com.google.ar:core:1.58.0")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    testImplementation("junit:junit:4.13.2")
}
