// SPDX-License-Identifier: Apache-2.0
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    `maven-publish`
}

android {
    namespace = "io.github.wettyserial.g5"
    compileSdk = 35
    buildToolsVersion = "35.0.0"
    defaultConfig {
        // CompanionDeviceManager / AssociationInfo / BluetoothGatt.writeCharacteristic が API 33
        minSdk = 33
        consumerProguardFiles("consumer-rules.pro")
    }
    publishing {
        singleVariant("release") { withSourcesJar() }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    // 公開 API が StateFlow / SharedFlow を返すため利用側のコンパイルにも要る
    api(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}

// JitPack: implementation("com.github.wetty-serial:dpvr-link:v0.1.1")
afterEvaluate {
    publishing {
        publications {
            create<MavenPublication>("release") {
                from(components["release"])
                groupId = "com.github.wetty-serial"
                artifactId = "g5-sdk"
                version = (findProperty("version") as String?)?.takeIf { it != "unspecified" } ?: "0.1.1"
                pom {
                    name.set("G5 SDK")
                    description.set("Unofficial Android SDK for DPVR G5 smart glasses (BLE / Wi-Fi Direct / RTSP)")
                    url.set("https://github.com/wetty-serial/dpvr-link")
                    licenses { license { name.set("Apache-2.0"); url.set("https://www.apache.org/licenses/LICENSE-2.0") } }
                }
            }
        }
    }
}
