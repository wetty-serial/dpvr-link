package dev.dpvr.g5.ai

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * GPT-Live の `oai-events` DataChannel プロトコル（設計 §7.5、`apps/desktop/src/lib/voice-live.ts` 準拠）。
 * Android に依存しない純粋関数だけを置き、JVM 単体テストで検証する。
 */

/** 話者。字幕と委任コンテキストの両方で使う。 */
enum class LiveSpeaker { USER, ASSISTANT }

/** 字幕 1 断片（start_ms / end_ms はベンダーの音声時刻）。 */
data class LiveTranscriptFragment(
    val speaker: LiveSpeaker,
    val text: String,
    val startMs: Long = 0,
    val endMs: Long = 0,
)

/** GPT-Live の DataChannel イベント（`voice-live.ts` の LiveServerEvent）。 */
sealed interface LiveVoiceEvent {
    data class Started(val sessionId: String?) : LiveVoiceEvent

    data class Transcript(val fragment: LiveTranscriptFragment) : LiveVoiceEvent

    data class Delegation(val id: String) : LiveVoiceEvent

    data class Closed(val reason: String, val usageSeconds: Double?) : LiveVoiceEvent

    data class Error(val message: String, val code: String?) : LiveVoiceEvent

    data class Other(val type: String) : LiveVoiceEvent
}

/** 委任内容（`delegationPrompt` の結果）。 */
data class DelegationPrompt(val prompt: String, val context: String)

/** 履歴へ渡す会話 1 ターン（[assistant] = アシスタント側）。 */
data class LiveTurn(val assistant: Boolean, val text: String)

/** ベンダーの commentary / thinking 1 件あたりの上限（500 トークン ≒ 1400 文字）。 */
const val LIVE_APPEND_CHAR_LIMIT: Int = 1_400

/** 委任に添える会話窓（直近 5 分・最大 80 断片）。 */
const val LIVE_CONTEXT_WINDOW_MS: Long = 5 * 60_000L
const val LIVE_CONTEXT_MAX_FRAGMENTS: Int = 80

/** 履歴のシード上限（直近 24 通・6000 文字、1 通 1200 文字）。 */
const val LIVE_HISTORY_MAX_MESSAGES: Int = 24
const val LIVE_HISTORY_MAX_CHARS: Int = 6_000

private val WHITESPACE = Regex("\\s+")
private val SENTENCE_BOUNDARY = Regex("(?<=[.!?])\\s+")

/**
 * `oai-events` の 1 フレームをデコードする。イベントでない・壊れた JSON・delegation id 無しは null。
 * 未知の type も [LiveVoiceEvent.Other] として返す（呼び側は無視する）。
 */
fun parseLiveVoiceEvent(raw: String): LiveVoiceEvent? {
    val frame = runCatching { hermesJson.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
    val type = frame.string("type") ?: return null
    return when (type) {
        "session.started" -> LiveVoiceEvent.Started((frame["session"] as? JsonObject)?.string("id"))
        "session.input_transcript.delta" -> transcript(frame, LiveSpeaker.USER)
        "session.output_transcript.delta" -> transcript(frame, LiveSpeaker.ASSISTANT)
        "session.delegation.created" -> {
            val id = (frame["delegation"] as? JsonObject)?.string("id")
            if (id.isNullOrBlank()) null else LiveVoiceEvent.Delegation(id)
        }
        "session.closed" -> LiveVoiceEvent.Closed(
            reason = frame.string("reason").orEmpty(),
            usageSeconds = (frame["usage"] as? JsonObject)?.let { it["seconds"] as? JsonPrimitive }?.doubleOrNull,
        )
        "error" -> {
            val error = frame["error"] as? JsonObject
            LiveVoiceEvent.Error(
                message = error?.string("message") ?: "GPT-Live error",
                code = error?.string("code"),
            )
        }
        else -> LiveVoiceEvent.Other(type)
    }
}

private fun transcript(frame: JsonObject, speaker: LiveSpeaker): LiveVoiceEvent.Transcript =
    LiveVoiceEvent.Transcript(
        LiveTranscriptFragment(
            speaker = speaker,
            text = frame.string("delta").orEmpty(),
            startMs = (frame["start_ms"] as? JsonPrimitive)?.longOrNull ?: 0,
            endMs = (frame["end_ms"] as? JsonPrimitive)?.longOrNull ?: 0,
        ),
    )

private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

/**
 * 返答を commentary 用に文境界で分割する（`chunkForCommentary` の移植）。空白は 1 個へ畳み、
 * 1 文が上限を超えたら上限で切る。空文字は空リスト。
 */
fun chunkForCommentary(text: String, limit: Int = LIVE_APPEND_CHAR_LIMIT): List<String> {
    require(limit > 0) { "limit must be positive" }
    val clean = text.replace(WHITESPACE, " ").trim()
    if (clean.isEmpty()) return emptyList()
    if (clean.length <= limit) return listOf(clean)

    val chunks = mutableListOf<String>()
    var current = ""
    for (sentence in clean.split(SENTENCE_BOUNDARY)) {
        if (sentence.length > limit) {
            if (current.isNotEmpty()) {
                chunks += current
                current = ""
            }
            var index = 0
            while (index < sentence.length) {
                chunks += sentence.substring(index, minOf(index + limit, sentence.length))
                index += limit
            }
            continue
        }
        val candidate = if (current.isEmpty()) sentence else "$current $sentence"
        if (candidate.length > limit) {
            chunks += current
            current = sentence
        } else {
            current = candidate
        }
    }
    if (current.isNotEmpty()) chunks += current
    return chunks
}

/**
 * 新規セッションのシード履歴（`toLiveHistory` の移植）。新しい方から [maxChars] 文字・
 * [maxMessages] 通まで拾い、古い順に返す。1 通は 1200 文字へ切る。
 */
fun toLiveHistory(
    turns: List<LiveTurn>,
    maxMessages: Int = LIVE_HISTORY_MAX_MESSAGES,
    maxChars: Int = LIVE_HISTORY_MAX_CHARS,
): List<HermesLiveHistoryTurn> {
    val out = ArrayDeque<HermesLiveHistoryTurn>()
    var budget = maxChars
    for (turn in turns.asReversed()) {
        val text = turn.text.replace(WHITESPACE, " ").trim().take(1_200)
        if (text.isEmpty()) continue
        if (out.size >= maxMessages || budget - text.length < 0) break
        budget -= text.length
        out.addFirst(
            HermesLiveHistoryTurn(
                role = if (turn.assistant) "assistant" else "user",
                content = listOf(
                    HermesLiveHistoryPart(
                        type = if (turn.assistant) "output_text" else "input_text",
                        text = text,
                    ),
                ),
            ),
        )
    }
    return out.toList()
}

/** 直近の会話窓（最後の断片の end_ms から [windowMs] 以内・最大 [maxFragments] 件）。 */
fun transcriptWindow(
    fragments: List<LiveTranscriptFragment>,
    maxFragments: Int = LIVE_CONTEXT_MAX_FRAGMENTS,
    windowMs: Long = LIVE_CONTEXT_WINDOW_MS,
): List<LiveTranscriptFragment> {
    val last = fragments.lastOrNull() ?: return emptyList()
    val floor = last.endMs - windowMs
    return fragments.filter { it.endMs >= floor }.takeLast(maxFragments)
}

/**
 * 委任 1 件の送信内容（`delegationPrompt` の移植）。連続する同じ話者の断片を結合し、
 * [DelegationPrompt.prompt] は最後のユーザー発話（無ければ文脈の末尾 400 文字）、
 * [DelegationPrompt.context] は `User:` / `Voice assistant:` の行列。
 */
fun delegationPrompt(fragments: List<LiveTranscriptFragment>): DelegationPrompt {
    val turns = mutableListOf<LiveTranscriptFragment>()
    for (fragment in fragments) {
        val last = turns.lastOrNull()
        if (last != null && last.speaker == fragment.speaker) {
            turns[turns.lastIndex] = last.copy(text = last.text + fragment.text)
        } else {
            turns += fragment
        }
    }
    val lastUser = turns.lastOrNull { it.speaker == LiveSpeaker.USER }
    val prompt = (lastUser?.text ?: "").replace(WHITESPACE, " ").trim()
    val transcript = turns
        .map { "${if (it.speaker == LiveSpeaker.USER) "User" else "Voice assistant"}: ${it.text.replace(WHITESPACE, " ").trim()}" }
        .filter { !it.endsWith(": ") }
        .joinToString("\n")
    return DelegationPrompt(prompt = prompt.ifEmpty { transcript.takeLast(400) }, context = transcript)
}

/** 字幕リストの上限管理（`voice-live.ts` の 2000 → 1500 と同じ）。 */
fun trimTranscript(fragments: List<LiveTranscriptFragment>): List<LiveTranscriptFragment> =
    if (fragments.size <= 2_000) fragments else fragments.takeLast(1_500)

// ── 送信イベント ────────────────────────────────────────────────────────────────────────────

/** `session.thinking.append`。空白を畳んで 1400 文字へ切る。空なら送らない（null）。 */
fun thinkingAppend(delegationId: String?, eventId: String, content: String): String? {
    val text = content.replace(WHITESPACE, " ").trim().take(LIVE_APPEND_CHAR_LIMIT)
    if (text.isEmpty()) return null
    return buildJsonObject {
        put("type", "session.thinking.append")
        if (delegationId != null) put("delegation_id", delegationId)
        put("event_id", eventId)
        put("content", text)
    }.toString()
}

/** `session.commentary.append`（分割は [chunkForCommentary] 側で行う）。 */
fun commentaryAppend(delegationId: String?, eventId: String, content: String): String =
    buildJsonObject {
        put("type", "session.commentary.append")
        if (delegationId != null) put("delegation_id", delegationId)
        put("event_id", eventId)
        put("content", content)
    }.toString()

/** ミュート通知。ローカルトラックの [org.webrtc.MediaStreamTrack.setEnabled] と併用する。 */
fun inputAudioMuteEvent(muted: Boolean, eventId: String): String =
    buildJsonObject {
        put("type", if (muted) "session.input_audio.mute" else "session.input_audio.unmute")
        put("event_id", eventId)
    }.toString()

/** 正常終了要求。`session.closed` を待ってから回線を閉じる。 */
fun sessionCloseEvent(): String = buildJsonObject { put("type", "session.close") }.toString()
