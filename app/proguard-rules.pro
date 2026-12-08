# R8 設定（release）。アプリ本体はリフレクションを使わないが、依存ライブラリが使う。

-keepattributes Signature,*Annotation*,EnclosingMethod,InnerClasses

# --- kotlinx.serialization ---
# 公式の R8 規則: @Serializable を付けたクラスだけを対象に Companion / $$serializer / serializer() を残す。
# パッケージ全体（dev.dpvr.g5.**）を keep しないので、クラスごとの難読化の非対称も起きない。
-if @kotlinx.serialization.Serializable class **
-keepclassmembers class <1> {
    static <1>$Companion Companion;
}
-if @kotlinx.serialization.Serializable class ** {
    static **$* *;
}
-keepclassmembers class <2>$<3> {
    kotlinx.serialization.KSerializer serializer(...);
}
-if @kotlinx.serialization.Serializable class ** {
    public static ** INSTANCE;
}
-keepclassmembers class <1> {
    public static <1> INSTANCE;
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class dev.dpvr.g5.**$$serializer { *; }
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault
-dontwarn kotlinx.serialization.**

# 保存済み設定・書出 JSON の enum は「エントリ名」で読み書きするため、名前を難読化しない
# （SettingsRepository.enumOr / VideoFilter / VideoStabilize）。
-keepclassmembers enum dev.dpvr.g5.** { *; }

# --- OkHttp ---
# 実行時に TLS 実装や http2 実装をリフレクションで探す。無いものは警告で流す。
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-keepnames class okhttp3.internal.publicsuffix.PublicSuffixDatabase

# --- WebRTC (io.getstream:stream-webrtc-android) ---
# native 側が JNI でクラス名・メソッド名を直接引く。AAR が consumer 規則で
# `-keep class org.webrtc.** { *; }` を同梱しているため、ここには重複して書かない。
-dontwarn org.webrtc.**

# --- RootEncoder (com.pedro.**) ---
# rtmp/rtsp/srt クライアント。JNI も Class.forName も使っていない（2.8.2 の AAR を確認）ため、
# 直接参照しているクラスは R8 が残す。名前だけ自身で引けるよう保持し、最適化は妨げない。
-keepnames class com.pedro.** { *; }
-dontwarn com.pedro.**

# --- 除外した RootEncoder の任意依存（ktor / kotlinx-serialization）---
# 使わないがクラス参照が残るため、R8 の missing class で止めない。
-dontwarn io.ktor.**
-dontwarn org.slf4j.**

# --- AndroidX / Coil / DataStore は consumer rules 同梱、追加指定なし ---
