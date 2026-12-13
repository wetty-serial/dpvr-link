package dev.dpvr.g5.ui.ai

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dpvr.g5.R
import dev.dpvr.g5.ai.HermesSession
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import dev.dpvr.g5.ui.theme.Spacing

/**
 * 履歴シート（設計 §4.2-4）: `GET /api/sessions` の一覧。タイトル・更新日時・短縮 ID・件数を出し、
 * 行タップで再開、行の [ai_action_copy_id] で ID をコピーする。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistorySheet(
    load: suspend () -> List<HermesSession>?,
    onResume: (HermesSession) -> Unit,
    onCopy: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var sessions by remember { mutableStateOf<List<HermesSession>?>(null) }
    var loading by remember { mutableStateOf(true) }
    var attempt by remember { mutableIntStateOf(0) }

    LaunchedEffect(attempt) {
        loading = true
        sessions = load()
        loading = false
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = Spacing.lg)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.ai_history_title),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.ai_action_close))
                }
            }
            val list = sessions
            when {
                loading -> Box(
                    modifier = Modifier.fillMaxWidth().height(160.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator()
                }
                // §3 U10-⑧: 失敗時は理由と再試行、余白を出す。
                list == null -> Column(
                    modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.xl),
                    verticalArrangement = Arrangement.spacedBy(Spacing.sm),
                ) {
                    Text(
                        text = stringResource(R.string.ai_history_failed),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                    TextButton(onClick = { attempt++ }) {
                        Text(stringResource(R.string.common_retry))
                    }
                }
                list.isEmpty() -> Text(
                    text = stringResource(R.string.ai_history_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = Spacing.lg),
                )
                else -> LazyColumn(Modifier.fillMaxWidth().heightIn(max = 480.dp)) {
                    items(list) { session ->
                        HistoryRow(session = session, onResume = onResume, onCopy = onCopy)
                    }
                }
            }
            Spacer(Modifier.height(Spacing.xl))
        }
    }
}

@Composable
private fun HistoryRow(session: HermesSession, onResume: (HermesSession) -> Unit, onCopy: (String) -> Unit) {
    val title = session.title?.takeIf { it.isNotBlank() }
        ?: session.preview?.takeIf { it.isNotBlank() }
        ?: stringResource(R.string.ai_history_untitled)
    val time = formatTime(session.lastActive ?: session.startedAt)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onResume(session) }
            .padding(vertical = Spacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = stringResource(
                    R.string.ai_history_meta,
                    time,
                    session.id.take(SHORT_ID_LENGTH),
                    session.messageCount,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        IconButton(onClick = { onCopy(session.id) }) {
            Icon(Icons.Outlined.ContentCopy, contentDescription = stringResource(R.string.ai_action_copy_id))
        }
    }
}

private const val SHORT_ID_LENGTH = 8

private val TIME_FORMAT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("M/d HH:mm").withZone(ZoneId.systemDefault())

private fun formatTime(epochSeconds: Double?): String =
    epochSeconds?.let { TIME_FORMAT.format(Instant.ofEpochSecond(it.toLong())) } ?: "—"
