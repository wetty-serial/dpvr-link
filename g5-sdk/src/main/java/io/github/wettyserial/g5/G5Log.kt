// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * SDK の 1 行ログ（`READY`, `RX cmd=0x.. 名前 data=..`, `STATE n` など）。logcat と直近 200 行のリングに残す。
 * 利用側アプリも同じ口に書けば、診断ログを 1 本で読める。
 */
object G5Log {
    /** logcat のタグ。 */
    @Volatile var tag: String = "G5Sdk"

    private const val CAPACITY = 200
    private val timeFormat = DateTimeFormatter.ofPattern("HH:mm:ss")
    private val buffer = ArrayDeque<String>(CAPACITY)
    private val _lines = MutableStateFlow<List<String>>(emptyList())

    /** 直近のログ。新しい順（先頭が最新）、各行の先頭に HH:mm:ss。 */
    val lines: StateFlow<List<String>> = _lines.asStateFlow()

    fun i(line: String) {
        runCatching { Log.i(tag, line) }
        add(line)
    }

    @Synchronized
    private fun add(line: String) {
        if (buffer.size == CAPACITY) buffer.removeLast()
        buffer.addFirst("${LocalTime.now().format(timeFormat)} $line")
        _lines.value = buffer.toList()
    }
}
