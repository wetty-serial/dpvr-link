import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.roborazzi)
}

android {
    namespace = "dev.dpvr.g5"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "dev.dpvr.g5"
        // CompanionDeviceManager / AssociationInfo / BluetoothGatt.writeCharacteristic が API 33 のため
        minSdk = 33
        targetSdk = 35
        versionCode = 4
        versionName = "1.3.1"
        // 実機（Nothing Phone 4a Pro）は arm64 のみ。ffmpeg-kit のネイティブ部を他 ABI 分入れない
        ndk { abiFilters += "arm64-v8a" }
    }

    signingConfigs {
        getByName("debug") {
            // 既存インストール（CDM 関連付け・ボンド）を壊さないよう debug.keystore を固定
            storeFile = file("${System.getProperty("user.home")}/.android/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            // 既存インストール（CDM 関連付け・ボンド）を保つため、debug と同じ証明書で署名する。
            // TODO: 配布前に専用鍵へ
            signingConfig = signingConfigs.getByName("debug")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    testOptions {
        unitTests {
            // Robolectric が res/strings.xml とテーマを読むために必要（スクリーンショット · docs/ui-spacing-audit.md）。
            isIncludeAndroidResources = true
            all {
                it.systemProperty("robolectric.graphicsMode", "NATIVE")
                // 実画像テスト（captures/）と Robolectric のネイティブ描画を同じ JVM で回すと落ちるため分ける
                it.maxHeapSize = "3g"
                // スクリーンショット（Robolectric NATIVE 描画）は環境によって JVM ごと異常終了することがあるため、
                // 既定の単体テストから外し `-Pscreenshots` のときだけ回す（./gradlew :app:recordRoborazziDebug -Pscreenshots）
                if (!project.hasProperty("screenshots")) it.exclude("**/*Screenshot*")
            }
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":g5-sdk"))
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    // アプリ全体の前面/背面（ProcessLifecycleOwner）。GlassRepository のポーリング停止に使う
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.nanohttpd)
    implementation(libs.coil.compose)
    implementation(libs.coil.video)
    // RootEncoder の低レイヤークライアント（RtmpClient/RtspClient/SrtClient）だけを使う。
    // :library は WebRTC(whip) や OpenGL(encoder) まで引くため、配信 3 方式の artifact を直接取る。
    implementation(libs.rootencoder.rtmp) { excludeRootEncoderExtras() }
    implementation(libs.rootencoder.rtsp) { excludeRootEncoderExtras() }
    implementation(libs.rootencoder.srt) { excludeRootEncoderExtras() }
    // GPT-Live の WebRTC（設計 §3.2・§7.5）
    implementation(libs.stream.webrtc.android)
    // 写真編集 v1.1（設計 §5.3）: EXIF 複製 + 動画書出 + バックグラウンド処理
    implementation(libs.androidx.exifinterface)
    implementation(libs.onnxruntime.android)
    implementation(libs.androidx.media3.common)
    implementation(libs.androidx.media3.effect)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.transformer)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.ffmpegkit.min.gpl)
    implementation(libs.smart.exception.java)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    // スクリーンショット（JVM のみ。端末不要）: Robolectric ＋ Roborazzi
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.ext.junit)
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.compose)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}

/** RootEncoder:common が引く ktor（SocketType.KTOR 用）と serialization は使わない。JAVA ソケット固定。
 * 残すと Kotlin 2.3 でビルドされた jar が混ざり、このプロジェクトの Kotlin では読めない。 */
fun ExternalModuleDependency.excludeRootEncoderExtras() {
    exclude(group = "io.ktor")
    exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-serialization-core")
    exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-serialization-json")
    exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-serialization-core-jvm")
    exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-serialization-json-jvm")
}
