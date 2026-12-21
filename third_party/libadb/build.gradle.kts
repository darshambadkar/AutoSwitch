// libadb-android by Muntashir Al-Islam, vendored from
// https://github.com/MuntashirAkon/libadb-android (commit 5c2acd4).
// Used under Apache-2.0 (the project is GPL-3.0-or-later OR Apache-2.0). See COPYING and LICENSES/.
plugins {
    id("com.android.library")
}

android {
    namespace = "io.github.muntashirakon.adb"
    compileSdk = 35
    defaultConfig { minSdk = 26 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    lint { targetSdk = 35 }
}

dependencies {
    implementation("androidx.annotation:annotation:1.9.1")
    implementation("org.bouncycastle:bcprov-jdk15to18:1.87")
    implementation(project(":spake2"))
}
