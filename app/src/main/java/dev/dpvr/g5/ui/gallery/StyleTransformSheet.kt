package dev.dpvr.g5.ui.gallery

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import dev.dpvr.g5.R
import dev.dpvr.g5.ai.GeminiStylePreset
import dev.dpvr.g5.ui.MediaThumbnail
import dev.dpvr.g5.ui.theme.Spacing
import dev.dpvr.g5.wifi.LocalMedia

/**
 * ギャラリーの写真から開く Gemini スタイル変換 Bottom Sheet（設計書 §5.4）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun StyleTransformSheet(
    media: LocalMedia,
    loader: ImageLoader,
    selectedPreset: GeminiStylePreset?,
    customPrompt: String,
    running: Boolean,
    onSelectPreset: (GeminiStylePreset?) -> Unit,
    onCustomPromptChange: (String) -> Unit,
    onDismiss: () -> Unit,
    onTransform: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = { if (!running) onDismiss() },
        sheetState = sheetState,
    ) {
        StyleTransformSheetContent(
            fileName = media.file.name,
            selectedPreset = selectedPreset,
            customPrompt = customPrompt,
            running = running,
            onSelectPreset = onSelectPreset,
            onCustomPromptChange = onCustomPromptChange,
            onDismiss = onDismiss,
            onTransform = onTransform,
            thumbnail = {
                MediaThumbnail(
                    media = media,
                    loader = loader,
                    modifier = Modifier.fillMaxSize(),
                    contentDescription = null,
                )
            },
            modifier = Modifier.navigationBarsPadding(),
        )
    }
}

/** Bottom Sheet の本体（スクリーンショットテスト・Preview 向けに状態分離）。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun StyleTransformSheetContent(
    fileName: String,
    selectedPreset: GeminiStylePreset?,
    customPrompt: String,
    running: Boolean,
    onSelectPreset: (GeminiStylePreset?) -> Unit,
    onCustomPromptChange: (String) -> Unit,
    onDismiss: () -> Unit,
    onTransform: () -> Unit,
    modifier: Modifier = Modifier,
    thumbnail: @Composable () -> Unit = {},
) {
    val canTransform = !running && (selectedPreset != null || customPrompt.isNotBlank())
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.lg, vertical = Spacing.md),
        verticalArrangement = Arrangement.spacedBy(Spacing.md),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(MaterialTheme.shapes.small)
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                contentAlignment = Alignment.Center,
            ) {
                thumbnail()
            }
            Spacer(Modifier.width(Spacing.md))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.style_transform_title),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = fileName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
            verticalArrangement = Arrangement.spacedBy(Spacing.xs),
        ) {
            GeminiStylePreset.entries.forEach { preset ->
                val selected = selectedPreset == preset
                FilterChip(
                    selected = selected,
                    onClick = { onSelectPreset(if (selected) null else preset) },
                    enabled = !running,
                    label = { Text(stringResource(preset.labelRes)) },
                )
            }
        }

        OutlinedTextField(
            value = customPrompt,
            onValueChange = onCustomPromptChange,
            enabled = !running,
            label = { Text(stringResource(R.string.style_transform_custom_label)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        Text(
            text = stringResource(R.string.gemini_privacy_notice),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (running) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onDismiss, enabled = !running) {
                Text(stringResource(R.string.cancel))
            }
            Button(onClick = onTransform, enabled = canTransform) {
                Text(
                    stringResource(
                        if (running) R.string.style_transform_running else R.string.style_transform_action,
                    ),
                )
            }
        }
    }
}
