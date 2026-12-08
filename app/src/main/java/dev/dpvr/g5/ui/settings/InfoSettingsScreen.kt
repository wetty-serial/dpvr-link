package dev.dpvr.g5.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dpvr.g5.BuildConfig
import dev.dpvr.g5.R
import io.github.wettyserial.g5.ble.LogRing
import dev.dpvr.g5.ui.LocalSnackbarHostState
import kotlinx.coroutines.launch
import dev.dpvr.g5.ui.theme.Spacing

/** 情報: バージョン・ライセンス・診断ログ。 */
@Composable
fun InfoSettingsScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val lines by LogRing.lines.collectAsStateWithLifecycle()
    val licenses = stringArrayResource(R.array.settings_licenses)
    val snackbar = LocalSnackbarHostState.current
    val scope = rememberCoroutineScope()
    val copiedMessage = stringResource(R.string.settings_copied)
    // §3 U11-⑤: 入れ子スクロールをやめ、新しい 50 行だけを並べる（全件はコピーで取る）。
    // LogRing.lines は先頭が最新なので takeLast だと最古が出てしまう。
    val shown = remember(lines) { lines.take(LOG_LINES_VISIBLE) }
    val shownText = remember(shown) { shown.joinToString("\n") }
    val logText = remember(lines) { lines.joinToString("\n") }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = Spacing.xl),
    ) {
        item {
            SettingsValueItem(R.string.settings_info_version, BuildConfig.VERSION_NAME)
        }
        item { HorizontalDivider() }
        item { SettingsSectionHeader(R.string.settings_info_licenses) }
        itemsIndexed(licenses, key = { index, _ -> index }) { _, license ->
            ListItem(headlineContent = { Text(license) })
            HorizontalDivider()
        }
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = Spacing.lg, end = Spacing.xs, top = Spacing.lg),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.settings_info_log),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    enabled = lines.isNotEmpty(),
                    onClick = {
                        context.getSystemService(ClipboardManager::class.java)
                            ?.setPrimaryClip(ClipData.newPlainText(context.getString(R.string.app_name), logText))
                        scope.launch { snackbar.showSnackbar(copiedMessage) }
                    },
                ) { Text(stringResource(R.string.settings_copy)) }
            }
        }
        item {
            if (shown.isEmpty()) {
                Text(
                    text = stringResource(R.string.settings_info_log_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.md),
                )
            } else {
                Text(
                    text = shownText,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.lg, vertical = Spacing.xs),
                )
            }
        }
    }
}

/** 画面に出すログ行数（先頭＝最新から）。 */
private const val LOG_LINES_VISIBLE = 50
