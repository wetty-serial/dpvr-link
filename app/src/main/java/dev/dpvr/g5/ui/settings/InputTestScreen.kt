package dev.dpvr.g5.ui.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleStartEffect
import dev.dpvr.g5.R
import dev.dpvr.g5.input.InputEvent
import dev.dpvr.g5.input.InputEvents
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.launch
import dev.dpvr.g5.ui.theme.Spacing

/** 受信 1 行。正規化イベントと生キー（TAP key=… の行）を同じ新しい順の並びに混ぜる。 */
private sealed interface Received {
    /** LazyColumn の key。同じキーが続いても並びが壊れないよう連番を持つ。 */
    val id: Long
    val time: String

    data class Event(val event: InputEvent, override val id: Long, override val time: String) : Received

    data class Tap(val raw: RawKey?, override val id: Long, override val time: String) : Received
}

/** 生ログ `TAP key=85 action=down` を分解したもの。解析できなければ null。 */
internal data class RawKey(val code: Int, val down: Boolean)

private val KEY_CODE_REGEX = Regex("key=(\\d+)")

internal fun parseKeyLine(line: String): RawKey? {
    val code = KEY_CODE_REGEX.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: return null
    val down = when {
        line.contains("action=down") -> true
        line.contains("action=up") -> false
        else -> return null
    }
    return RawKey(code, down)
}

private val TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm:ss")
private const val PROBE_SECONDS = 3_600
private const val MAX_ROWS = 100

/** 入力テスト: 前面の間だけプローブを有効にし、受信した入力名を新しい順に並べる。 */
@Composable
fun InputTestScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var received by remember { mutableStateOf(emptyList<Received>()) }
    var nextId by remember { mutableLongStateOf(0L) }

    // 前面（STARTED）の間だけプローブする。裏に回ったら止める
    LifecycleStartEffect(Unit) {
        InputEvents.startProbe(context, PROBE_SECONDS)
        onStopOrDispose { InputEvents.stopProbe() }
    }
    LaunchedEffect(Unit) {
        launch {
            InputEvents.events.collect { event ->
                received = (listOf(Received.Event(event, nextId++, now())) + received).take(MAX_ROWS)
            }
        }
        // タップはどのキーコードで届くか未確定なので、生キーも人間向けに整えて出す
        launch {
            InputEvents.keys.collect { line ->
                received = (listOf(Received.Tap(parseKeyLine(line), nextId++, now())) + received).take(MAX_ROWS)
            }
        }
    }

    if (received.isEmpty()) {
        Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                text = stringResource(R.string.settings_input_test_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = Spacing.xl),
    ) {
        items(received, key = { it.id }) { row ->
            when (row) {
                is Received.Event -> ListItem(
                    headlineContent = { Text(inputLabel(row.event)) },
                    supportingContent = inputHint(row.event)?.let { hint -> { Text(hint) } },
                    trailingContent = { TimeText(row.time) },
                )
                is Received.Tap -> ListItem(
                    headlineContent = {
                        val key = row.raw
                        Text(
                            text = if (key != null) rawKeyLabel(key) else stringResource(R.string.settings_input_unknown),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    },
                    trailingContent = { TimeText(row.time) },
                )
            }
            HorizontalDivider()
        }
    }
}

@Composable
private fun TimeText(time: String) {
    Text(
        text = time,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** 生キーの表示名（キー番号＋押下/離上）。 */
@Composable
private fun rawKeyLabel(key: RawKey): String = stringResource(
    R.string.settings_input_key_event,
    key.code,
    stringResource(if (key.down) R.string.settings_input_key_down else R.string.settings_input_key_up),
)

private fun now(): String = LocalTime.now().format(TIME_FORMAT)
