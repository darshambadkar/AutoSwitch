import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Release signing. The key and its passwords are never committed. They come from
// keystore.properties in the project root (see README), or from environment variables in CI.
val signing = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun signingValue(key: String, env: String): String? = signing.getProperty(key) ?: System.getenv(env)

android {
    namespace = "com.darsh.autoswitch"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.darsh.autoswitch"
        minSdk = 26
        targetSdk = 35
        versionCode = 11
        versionName = "1.1.3"
    }

    val storePath = signingValue("storeFile", "AUTOSWITCH_KEYSTORE")
    signingConfigs {
        if (storePath != null) {
            create("release") {
                storeFile = rootProject.file(storePath)
                storePassword = signingValue("storePassword", "AUTOSWITCH_KEYSTORE_PASSWORD")
                keyAlias = signingValue("keyAlias", "AUTOSWITCH_KEY_ALIAS") ?: "autoswitch"
                keyPassword = signingValue("keyPassword", "AUTOSWITCH_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Without the key the release APK is left unsigned, never signed with the debug key.
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
        aidl = false
        buildConfig = false
    }
    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
    // No encrypted dependency report in the APK (open-source app stores flag it).
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.9.0")
    implementation("com.google.android.gms:play-services-location:21.3.0")

    // Built-in helper: pairs with the phone's own Wireless debugging (third_party/, see its README)
    implementation(project(":libadb"))
    implementation("org.bouncycastle:bcpkix-jdk15to18:1.87")
    // Android 11 only: lets pairing reach the platform's TLS key export, as Shizuku does.
    implementation("org.lsposed.hiddenapibypass:hiddenapibypass:6.1")

    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
}
