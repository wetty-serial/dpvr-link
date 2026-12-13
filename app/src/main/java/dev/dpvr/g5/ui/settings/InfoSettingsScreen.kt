package dev.dpvr.g5.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dpvr.g5.BuildConfig
import dev.dpvr.g5.R
import dev.dpvr.g5.ui.LocalSnackbarHostState
import dev.dpvr.g5.ui.theme.Spacing
import io.github.wettyserial.g5.G5Log
import kotlinx.coroutines.launch

/** アプリ情報: バージョン・ライセンス・診断ログコピー（本文は展開しない）。 */
@Composable
fun InfoSettingsScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val lines by G5Log.lines.collectAsStateWithLifecycle()
    val licenses = stringArrayResource(R.array.settings_licenses)
    val snackbar = LocalSnackbarHostState.current
    val scope = rememberCoroutineScope()
    val copiedMessage = stringResource(R.string.settings_info_log_copy_done)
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
            ListItem(
                headlineContent = { Text(stringResource(R.string.settings_info_log_copy)) },
                leadingContent = { Icon(Icons.Outlined.ContentCopy, contentDescription = null) },
                modifier = Modifier.clickable(enabled = lines.isNotEmpty()) {
                    context.getSystemService(ClipboardManager::class.java)
                        ?.setPrimaryClip(ClipData.newPlainText(context.getString(R.string.app_name), logText))
                    scope.launch { snackbar.showSnackbar(copiedMessage) }
                },
            )
            HorizontalDivider()
        }
    }
}
