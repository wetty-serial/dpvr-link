package io.github.wettyserial.g5.ble

import java.time.LocalTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * G5App（logcat tag）の直近ログを保持するメモリ内リングバッファ。
 * 設定 → 情報 → 診断ログが読む。プロセス終了で消える。
 */
object LogRing {
    private const val CAPACITY = 200
    private val timeFormat = DateTimeFormatter.ofPattern("HH:mm:ss")
    private val buffer = ArrayDeque<String>(CAPACITY)
    private val _lines = MutableStateFlow<List<String>>(emptyList())

    /** 新しい順（先頭が最新）。 */
    val lines: StateFlow<List<String>> = _lines.asStateFlow()

    @Synchronized
    fun add(line: String) {
        if (buffer.size == CAPACITY) buffer.removeLast()
        buffer.addFirst("${LocalTime.now().format(timeFormat)} $line")
        _lines.value = buffer.toList()
    }
}
