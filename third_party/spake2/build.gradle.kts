// spake2-java by Muntashir Al-Islam, vendored from
// https://github.com/MuntashirAkon/spake2-java (commit 39dc3b8). LGPL-3.0, see LICENSE.
// A pure-Java SPAKE2 compatible with BoringSSL, which Android's wireless debugging pairing uses.
plugins {
    id("java-library")
}

java {
    sourceCompatibility = JavaVersion.VERSION_1_8
    targetCompatibility = JavaVersion.VERSION_1_8
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
