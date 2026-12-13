package dev.dpvr.g5.ai

/**
 * OpenAI 互換 API（`/v1` 形式）の接続設定。baseUrl の末尾スラッシュは送信時に落とす。
 * 例: baseUrl = "https://api.openai.com/v1"、model = "gpt-4o-mini"。
 */
data class OpenAiConfig(
    val baseUrl: String,
    val apiKey: String,
    val model: String,
    val sttModel: String = "whisper-1",
) {
    /** 末尾スラッシュを除いた接続先。 */
    val endpointBase: String get() = baseUrl.trimEnd('/')
}
