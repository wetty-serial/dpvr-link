package dev.dpvr.g5.ui.gallery

import dev.dpvr.g5.g5

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.LocationOn
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.SaveAlt
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.work.WorkInfo
import coil3.ImageLoader
import dev.dpvr.g5.R
import io.github.wettyserial.g5.state.ConnectionState
import dev.dpvr.g5.edit.VideoExportPhase
import dev.dpvr.g5.edit.VideoExportScheduler
import dev.dpvr.g5.edit.VideoExportState
import dev.dpvr.g5.edit.VideoExportStatus
import dev.dpvr.g5.ui.LocalSnackbarHostState
import dev.dpvr.g5.ui.MediaThumbnail
import dev.dpvr.g5.ui.rememberMediaImageLoader
import io.github.wettyserial.g5.wifi.G5WifiClient
import io.github.wettyserial.g5.wifi.GlassFile
import dev.dpvr.g5.wifi.LocalMedia
import dev.dpvr.g5.wifi.MediaLibrary
import dev.dpvr.g5.wifi.MediaLocationTagger
import dev.dpvr.g5.wifi.text
import io.github.wettyserial.g5.wifi.progressFraction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import dev.dpvr.g5.ui.theme.Spacing
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale

internal enum class Filter(val labelRes: Int) {
    ALL(R.string.filter_all),
    PHOTO(R.string.filter_photo),
    VIDEO(R.string.filter_video),
    AUDIO(R.string.filter_audio),
}

/** ギャラリーの表示状態。スクリーンショットと Preview のために Composable から状態を切り離す。 */
internal data class GalleryUiState(
    val connected: Boolean = false,
    val media: List<LocalMedia> = emptyList(),
    val filter: Filter = Filter.ALL,
    val transfer: G5WifiClient.TransferState = G5WifiClient.TransferState.Idle,
    val export: VideoExportState? = null,
    val pending: Int = 0,
    val transferring: Boolean = false,
    val selectedPaths: Set<String> = emptySet(),
)

/**
 * ギャラリー（設計書 §3 U9）。取得/停止・種別フィルタ・可変幅グリッド・複数選択・全画面プレビュー
 * （端末保存/共有/削除、写真・動画は編集口）。動画書出の進捗バーと完了時再読込も持つ（設計 §3.1）。
 * 前面の間だけ GlassRepository をポーリングして 0x42 の未取得件数を出す。
 *
 * @param onEditPhoto 写真編集の受け口（§4.1）。null の間はボタンを出したままタップで「準備中」を出す
 * @param onEditVideo 動画編集の受け口（§3.3）。未接続時はタップで「準備中」を出す
 * @param onSendToHermes 選択メディアの Hermes 送信口。null の間は「未実装」を出す
 */
@Composable
fun GalleryScreen(
    modifier: Modifier = Modifier,
    onEditPhoto: ((LocalMedia) -> Unit)? = null,
    onEditVideo: ((LocalMedia) -> Unit)? = null,
    onSendToHermes: ((List<LocalMedia>) -> Unit)? = null,
    showHermes: Boolean = true,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = LocalSnackbarHostState.current
    val transfer by G5WifiClient.transfer.collectAsStateWithLifecycle()
    val connection by g5.connection.collectAsStateWithLifecycle()
    val glassCount by g5.fileCount.collectAsStateWithLifecycle()
    val export by VideoExportStatus.state.collectAsStateWithLifecycle()
    val workInfos by remember { VideoExportScheduler.workInfos(context) }
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val loader = rememberMediaImageLoader()
    val connected = connection == ConnectionState.READY

    var media by remember { mutableStateOf(emptyList<LocalMedia>()) }
    var refresh by remember { mutableIntStateOf(0) }
    var filter by rememberSaveable { mutableStateOf(Filter.ALL) }
    var preview by remember { mutableStateOf<LocalMedia?>(null) }
    var selectedPaths by remember { mutableStateOf(emptySet<String>()) }
    var deleteTargets by remember { mutableStateOf<List<LocalMedia>>(emptyList()) }
    var deleteOnGlasses by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var deleteDoneCount by remember { mutableIntStateOf(0) }

    val selectionMode = selectedPaths.isNotEmpty()
    // 選択モード中は戻るボタンで選択解除する
    BackHandler(enabled = selectionMode) { selectedPaths = emptySet() }

    val transferring = transfer is G5WifiClient.TransferState.Connecting ||
        transfer is G5WifiClient.TransferState.Listing ||
        transfer is G5WifiClient.TransferState.Downloading
    val doneKey = (transfer as? G5WifiClient.TransferState.Done)?.count
    LaunchedEffect(doneKey, refresh) {
        media = withContext(Dispatchers.IO) { MediaLibrary.list(context) }
    }
    // 中断・失敗のあとも、そのラウンドまでに落ちたファイルを一覧へ反映する
    LaunchedEffect(transferring) {
        if (!transferring) refresh++
    }
    // 編集画面から戻ったときに一覧を取り直す（保存した *_edit_* を反映: 設計 §3.2）
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refresh++ }
    // 前面（STARTED）の間だけポーリングする。裏に回ったら止める
    LifecycleStartEffect(Unit) {
        g5.startPolling()
        onStopOrDispose { g5.stopPolling() }
    }

    val filtered = remember(media, filter) { media.filter { filter.matches(it.kind) } }
    // 一覧やフィルタ変化時に表示外の選択を落とす
    LaunchedEffect(filtered) {
        selectedPaths = GallerySelection.prune(selectedPaths, filtered.map { it.file.absolutePath })
    }
    val selectedItems = remember(filtered, selectedPaths) {
        filtered.filter { it.file.absolutePath in selectedPaths }
    }
    // 編集・ライブ録画はグラス側に無いので、未取得件数から除外する（設計 §4.1）
    val pending = remember(glassCount, media) {
        (glassCount - media.count { !it.isEdited && !it.isLiveRecording }).coerceAtLeast(0)
    }
    val fetch = { G5WifiClient.fetchAll(context) }
    fun notify(@androidx.annotation.StringRes message: Int) {
        scope.launch { snackbar.showSnackbar(context.getString(message)) }
    }
    // 書出完了で一覧を再読込＋Snackbar（設計 §3.1）。失敗も 1 回だけ知らせる。
    LaunchedEffect(export.phase, export.outputName) {
        when (export.phase) {
            VideoExportPhase.DONE -> {
                refresh++
                notify(R.string.save_done)
                VideoExportStatus.clear()
            }
            VideoExportPhase.FAILED -> {
                notify(R.string.edit_save_failed)
                VideoExportStatus.clear()
            }
            else -> Unit
        }
    }
    // プロセス外で進捗が失われた場合に備え、WorkInfo の実行中ジョブも見る（設計 §4.3.3）。
    val runningInfo = workInfos.lastOrNull { it.state == WorkInfo.State.RUNNING }
    val activeExport = if (export.isRunning) export else runningInfo?.let { VideoExportScheduler.stateOf(it) }

    GalleryContent(
        state = GalleryUiState(
            connected = connected,
            media = filtered,
            filter = filter,
            transfer = transfer,
            export = activeExport,
            pending = pending,
            transferring = transferring,
            selectedPaths = selectedPaths,
        ),
        onFetch = fetch,
        onStop = { G5WifiClient.stop() },
        onFilter = { filter = it },
        onCancelExport = {
            VideoExportScheduler.cancel(context)
            VideoExportStatus.clear()
        },
        onOpen = { preview = it },
        showHermes = showHermes,
        onToggleSelect = { item ->
            selectedPaths = GallerySelection.toggle(selectedPaths, item.file.absolutePath)
        },
        onClearSelection = { selectedPaths = emptySet() },
        onSelectAll = {
            selectedPaths = GallerySelection.toggleAll(selectedPaths, filtered.map { it.file.absolutePath })
        },
        onShareSelected = {
            if (selectedItems.isNotEmpty() && !shareItems(context, selectedItems)) {
                notify(R.string.failed)
            }
        },
        onDeleteSelected = {
            if (selectedItems.isNotEmpty()) {
                deleteOnGlasses = false
                deleteTargets = selectedItems
            }
        },
        onSendSelectedToHermes = {
            if (selectedItems.isNotEmpty()) {
                if (onSendToHermes != null) {
                    val items = selectedItems
                    selectedPaths = emptySet()
                    onSendToHermes(items)
                } else {
                    notify(R.string.gallery_unimplemented)
                }
            }
        },
        modifier = modifier,
    )

    preview?.let { item ->
        PreviewDialog(
            media = item,
            loader = loader,
            onEdit = when (item.kind) {
                GlassFile.Kind.PHOTO -> {
                    {
                        // 編集口が未接続の間はプレビューを閉じてから「準備中」を出す（共通 Snackbar はダイアログの背後に隠れるため）
                        preview = null
                        if (onEditPhoto != null) onEditPhoto(item) else notify(R.string.common_preparing)
                    }
                }
                GlassFile.Kind.VIDEO -> {
                    {
                        preview = null
                        if (onEditVideo != null) onEditVideo(item) else notify(R.string.common_preparing)
                    }
                }
                GlassFile.Kind.AUDIO -> null
            },
            onDismiss = { preview = null },
            onPlay = {
                preview = null
                if (!playExternal(context, item)) notify(R.string.failed)
            },
            onSave = {
                preview = null
                scope.launch {
                    val ok = withContext(Dispatchers.IO) { saveToMediaStore(context, item) }
                    notify(if (ok) R.string.save_done else R.string.failed)
                }
            },
            onShare = {
                preview = null
                if (!shareItems(context, listOf(item))) notify(R.string.failed)
            },
            onDelete = {
                deleteOnGlasses = false
                deleteTargets = listOf(item)
            },
        )
    }

    deleteTargets.takeIf { it.isNotEmpty() }?.let { targets ->
        val hasGlassEligible = targets.any { !it.isEdited && !it.isLiveRecording }
        AlertDialog(
            onDismissRequest = { if (!deleting) deleteTargets = emptyList() },
            properties = DialogProperties(dismissOnBackPress = !deleting, dismissOnClickOutside = !deleting),
            title = { Text(stringResource(R.string.delete)) },
            text = {
                Column {
                    Text(
                        if (targets.size == 1) {
                            stringResource(R.string.delete_message)
                        } else {
                            stringResource(R.string.delete_many_message, targets.size)
                        },
                    )
                    // グラス側に無いファイル（編集・ライブ録画）のみ、または未接続・転送中は選択肢を出さない
                    if (hasGlassEligible && connected && !transferring) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .toggleable(
                                    value = deleteOnGlasses,
                                    enabled = !deleting,
                                    role = Role.Checkbox,
                                    onValueChange = { deleteOnGlasses = it },
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = deleteOnGlasses, onCheckedChange = null, enabled = !deleting)
                            Spacer(Modifier.width(Spacing.sm))
                            Text(stringResource(R.string.glasses_side))
                        }
                    }
                    if (deleting) {
                        Spacer(Modifier.height(Spacing.md))
                        Text(
                            text = stringResource(R.string.delete_progress, deleteDoneCount, targets.size),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(Spacing.xs))
                        LinearProgressIndicator(
                            progress = { deleteDoneCount.toFloat() / targets.size.coerceAtLeast(1) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (deleting) return@TextButton
                        deleting = true
                        deleteDoneCount = 0
                        val glasses = deleteOnGlasses
                        scope.launch {
                            // 端末側を順に削除し、成功したものだけグラス側削除の対象にする
                            val succeeded = try {
                                val okList = mutableListOf<LocalMedia>()
                                for ((index, target) in targets.withIndex()) {
                                    val deleted = withContext(Dispatchers.IO) { target.file.delete() }
                                    if (deleted) okList.add(target)
                                    deleteDoneCount = index + 1
                                }
                                okList
                            } finally {
                                deleting = false
                            }
                            if (glasses) {
                                val remotePaths = succeeded
                                    .filter { !it.isEdited && !it.isLiveRecording }
                                    .map { MediaLibrary.remotePath(it.file.name) }
                                if (remotePaths.isNotEmpty()) {
                                    G5WifiClient.deleteOnGlasses(context, remotePaths)
                                }
                            }
                            val failedCount = targets.size - succeeded.size
                            deleteTargets = emptyList()
                            preview = null
                            selectedPaths = emptySet()
                            refresh++
                            when {
                                failedCount == 0 -> notify(R.string.delete_done)
                                succeeded.isEmpty() -> notify(R.string.failed)
                                else -> snackbar.showSnackbar(
                                    context.getString(R.string.delete_partial_done, succeeded.size, failedCount),
                                )
                            }
                        }
                    },
                    enabled = !deleting,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = {
                TextButton(onClick = { deleteTargets = emptyList() }, enabled = !deleting) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

/** 状態を受け取るギャラリー本体。一覧・フィルタ・進捗バーまで。プレビュー等のダイアログは状態側に残す。 */
@Composable
internal fun GalleryContent(
    state: GalleryUiState,
    onFetch: () -> Unit,
    onStop: () -> Unit,
    onFilter: (Filter) -> Unit,
    onCancelExport: () -> Unit,
    onOpen: (LocalMedia) -> Unit,
    modifier: Modifier = Modifier,
    loader: ImageLoader = rememberMediaImageLoader(),
    onToggleSelect: (LocalMedia) -> Unit = {},
    onClearSelection: () -> Unit = {},
    onSelectAll: () -> Unit = {},
    onShareSelected: () -> Unit = {},
    onDeleteSelected: () -> Unit = {},
    onSendSelectedToHermes: () -> Unit = {},
    showHermes: Boolean = true,
) {
    val selectionMode = state.selectedPaths.isNotEmpty()
    Column(modifier = modifier.fillMaxSize()) {
        if (selectionMode) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.sm, vertical = Spacing.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onClearSelection) {
                    Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.cancel))
                }
                Text(
                    text = stringResource(R.string.gallery_selected_count, state.selectedPaths.size),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onSelectAll) {
                    Text(stringResource(R.string.gallery_select_all))
                }
            }
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.lg, vertical = Spacing.sm),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
                ) {
                    Filter.entries.forEach { f ->
                        FilterChip(
                            selected = state.filter == f,
                            onClick = { onFilter(f) },
                            label = { Text(stringResource(f.labelRes)) },
                            shape = MaterialTheme.shapes.small,
                        )
                    }
                }
                // 転送中は取得を無効化し停止だけを出す（排他）
                if (state.transferring) {
                    OutlinedButton(onClick = onStop, shape = MaterialTheme.shapes.small) {
                        Text(stringResource(R.string.gallery_stop))
                    }
                }
                Button(
                    onClick = onFetch,
                    enabled = state.connected && !state.transferring,
                    shape = MaterialTheme.shapes.small,
                ) {
                    Text(stringResource(R.string.gallery_fetch))
                    if (state.pending > 0) {
                        Spacer(Modifier.width(Spacing.sm))
                        // Primary の地色の上なので、既定の error 色ではなく onPrimary で抜く
                        Badge(
                            containerColor = MaterialTheme.colorScheme.onPrimary,
                            contentColor = MaterialTheme.colorScheme.primary,
                        ) { Text("${state.pending}") }
                    }
                }
            }
        }
        TransferProgress(transfer = state.transfer, onRetry = onFetch, retryEnabled = state.connected)
        if (state.export != null) {
            ExportProgress(state = state.export, onCancel = onCancelExport)
        }
        if (state.media.isEmpty() && state.filter != Filter.ALL) {
            // フィルタで 0 件（メディア自体はある）と、1 件も無い状態を区別する
            EmptyGallery(
                connected = state.connected,
                blocking = state.transferring,
                title = stringResource(R.string.gallery_filter_empty),
                hint = stringResource(R.string.filter_all),
                onFetch = null,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            )
        } else if (state.media.isEmpty()) {
            EmptyGallery(
                connected = state.connected,
                blocking = state.transferring,
                title = stringResource(R.string.media_empty),
                hint = stringResource(
                    if (state.connected) R.string.gallery_empty_hint else R.string.live_disconnected_hint,
                ),
                onFetch = onFetch,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            )
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(112.dp),
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(Spacing.lg),
                horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
                verticalArrangement = Arrangement.spacedBy(Spacing.xs),
            ) {
                items(state.media, key = { it.file.absolutePath }) { item ->
                    val selected = item.file.absolutePath in state.selectedPaths
                    MediaCell(
                        media = item,
                        loader = loader,
                        exportPercent = state.export?.takeIf { it.sourceName == item.file.name }?.percent,
                        selectionMode = selectionMode,
                        selected = selected,
                        onClick = { if (selectionMode) onToggleSelect(item) else onOpen(item) },
                        onLongClick = { onToggleSelect(item) },
                    )
                }
            }
            if (selectionMode) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
                        .padding(horizontal = Spacing.xs, vertical = Spacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PreviewAction(
                        icon = Icons.Outlined.Share,
                        label = stringResource(R.string.share),
                        onClick = onShareSelected,
                        modifier = Modifier.weight(1f),
                    )
                    if (showHermes) {
                        PreviewAction(
                            icon = Icons.AutoMirrored.Outlined.Send,
                            label = stringResource(R.string.gallery_hermes),
                            onClick = onSendSelectedToHermes,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    PreviewAction(
                        icon = Icons.Outlined.Delete,
                        label = stringResource(R.string.delete),
                        onClick = onDeleteSelected,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

/** 空状態（設計書 §3 U9-②）。未取得なら取得へ誘導する。転送中は取得ボタンを出さない。 */
@Composable
private fun EmptyGallery(
    connected: Boolean,
    blocking: Boolean,
    title: String,
    hint: String,
    onFetch: (() -> Unit)?,
    modifier: Modifier,
) {
    Column(
        modifier = modifier.padding(Spacing.xl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            Icons.Outlined.PhotoLibrary,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(48.dp),
        )
        Spacer(Modifier.height(Spacing.md))
        Text(title, style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(Spacing.xs))
        Text(
            hint,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        if (connected && onFetch != null) {
            Spacer(Modifier.height(Spacing.lg))
            FilledTonalButton(onClick = onFetch, enabled = !blocking) {
                Text(stringResource(R.string.gallery_fetch))
            }
        }
    }
}

@Composable
private fun TransferProgress(
    transfer: G5WifiClient.TransferState,
    onRetry: () -> Unit,
    retryEnabled: Boolean,
) {
    when (transfer) {
        is G5WifiClient.TransferState.Connecting, is G5WifiClient.TransferState.Listing -> {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.lg))
        }
        is G5WifiClient.TransferState.Downloading -> {
            val fraction = progressFraction(transfer.bytes, transfer.size)
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.lg),
                verticalArrangement = Arrangement.spacedBy(Spacing.xs),
            ) {
                LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("${transfer.index}/${transfer.total}", style = MaterialTheme.typography.labelSmall)
                    Spacer(Modifier.width(Spacing.sm))
                    Text(
                        transfer.file,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text("${transfer.speed / 1024} kB/s", style = MaterialTheme.typography.labelSmall)
                }
            }
        }
        is G5WifiClient.TransferState.Failed -> {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.lg),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.failed),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                    Text(
                        text = transfer.error.text(LocalContext.current),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                TextButton(onClick = onRetry, enabled = retryEnabled) {
                    Text(stringResource(R.string.common_retry))
                }
            }
        }
        else -> Unit
    }
}

/** 動画書出の進捗（段階ラベル＋`%`＋元ファイル名＋`中止`、設計 §3.1）。 */
@Composable
private fun ExportProgress(state: VideoExportState, onCancel: () -> Unit) {
    val phaseLabel = stringResource(
        when (state.phase) {
            VideoExportPhase.ANALYZING -> R.string.edit_video_analyzing
            VideoExportPhase.EXPORTING -> R.string.edit_video_exporting
            else -> R.string.edit_video_processing
        },
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.lg, vertical = Spacing.xs),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(R.string.edit_video_progress, phaseLabel, state.percent),
                style = MaterialTheme.typography.labelMedium,
            )
            Spacer(Modifier.width(Spacing.sm))
            Text(
                text = state.sourceName,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onCancel) {
                Text(stringResource(R.string.edit_video_cancel))
            }
        }
        LinearProgressIndicator(
            progress = { state.percent / 100f },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** サムネイル 1 枚。動画はスクリム付きの再生アイコン、書出中は進捗バッジ、セル全体に種別＋ファイル名の読み上げ（§3 U9-④）。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MediaCell(
    media: LocalMedia,
    loader: ImageLoader,
    exportPercent: Int?,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    selectionMode: Boolean = false,
    selected: Boolean = false,
) {
    val description = "${stringResource(media.kind.labelRes)} ${media.file.name}"
    val shape = MaterialTheme.shapes.extraSmall
    val borderModifier = if (selected) {
        Modifier.border(2.dp, MaterialTheme.colorScheme.secondary, shape)
    } else {
        Modifier
    }
    val durationMs = rememberVideoDurationMs(media)
    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .clip(shape)
            .then(borderModifier)
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .combinedClickable(
                role = Role.Button,
                onClick = onClick,
                onLongClick = onLongClick,
            )
            .clearAndSetSemantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        MediaThumbnail(media = media, loader = loader, modifier = Modifier.fillMaxSize(), contentDescription = null)
        if (media.kind == GlassFile.Kind.VIDEO && durationMs > 0L) {
            Surface(
                color = Color.Black.copy(alpha = 0.62f),
                shape = MaterialTheme.shapes.extraSmall,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(Spacing.xs),
            ) {
                Text(
                    text = formatDuration(durationMs),
                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                    color = Color.White,
                    modifier = Modifier.padding(horizontal = Spacing.xs, vertical = 2.dp),
                )
            }
        }
        if (selectionMode) {
            if (selected) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(Spacing.xs)
                        .size(24.dp)
                        .background(MaterialTheme.colorScheme.secondary, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.Check,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSecondary,
                        modifier = Modifier.size(16.dp),
                    )
                }
            } else {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(Spacing.xs)
                        .size(24.dp)
                        .background(Color.Black.copy(alpha = 0.32f), CircleShape)
                        .border(2.dp, Color.White, CircleShape),
                )
            }
        }
        // 書出中の元動画セルに段階と % を出す（設計 §3.1）。バーは下端、% は右上へ分けて重ねない
        if (exportPercent != null) {
            LinearProgressIndicator(
                progress = { exportPercent / 100f },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(Spacing.stroke),
            )
            Badge(
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(Spacing.xs),
            ) { Text("$exportPercent%") }
        }
    }
}

/** 動画の尺（ms）。読めない・動画でないときは 0。ファイルが変わったら取り直す。 */
@Composable
private fun rememberVideoDurationMs(media: LocalMedia): Long {
    var duration by remember(media.file.absolutePath, media.modified) { mutableLongStateOf(0L) }
    LaunchedEffect(media.file.absolutePath, media.modified) {
        if (media.kind != GlassFile.Kind.VIDEO) return@LaunchedEffect
        duration = withContext(Dispatchers.IO) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(media.file.absolutePath)
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            } catch (_: Exception) {
                0L
            } finally {
                runCatching { retriever.release() }
            }
        }
    }
    return duration
}

/** 尺の表示（mm:ss、1 時間以上は h:mm:ss）。等幅数字で桁を揃える。 */
private fun formatDuration(durationMs: Long): String {
    val totalSeconds = (durationMs / 1000).coerceAtLeast(0L)
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) {
        "%d:%02d:%02d".format(hours, minutes, seconds)
    } else {
        "%d:%02d".format(minutes, seconds)
    }
}

/**
 * 全画面プレビュー（設計書 §3 U9-⑥ / §4.1）。上部バー（閉じる＋ファイル名）、中央は Fit 表示、
 * 下部アクションバーは 編集（写真・動画）・端末保存・共有・削除。
 */
@Composable
private fun PreviewDialog(
    media: LocalMedia,
    loader: ImageLoader,
    onEdit: (() -> Unit)?,
    onDismiss: () -> Unit,
    onPlay: () -> Unit,
    onSave: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
) {
    val context = LocalContext.current
    var location by remember(media.file.absolutePath, media.modified, media.size) {
        mutableStateOf<Pair<Double, Double>?>(null)
    }
    LaunchedEffect(media.file.absolutePath, media.modified, media.size) {
        location = withContext(Dispatchers.IO) { MediaLocationTagger.readLocation(media.file, media.kind) }
    }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .safeDrawingPadding(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.sm, vertical = Spacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.close))
                    }
                    Text(
                        media.file.name,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .background(MaterialTheme.colorScheme.surfaceContainerLowest),
                    contentAlignment = Alignment.Center,
                ) {
                    MediaThumbnail(
                        media = media,
                        loader = loader,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Fit,
                    )
                    if (media.kind == GlassFile.Kind.VIDEO || media.kind == GlassFile.Kind.AUDIO) {
                        FilledTonalButton(onClick = onPlay) {
                            Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(Spacing.sm))
                            Text(stringResource(R.string.gallery_play))
                        }
                    }
                }
                location?.let { (lat, lon) ->
                    val coords = String.format(Locale.US, "%.4f, %.4f", lat, lon)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clickable(role = Role.Button) { openGeoLocation(context, lat, lon) }
                            .padding(horizontal = Spacing.lg, vertical = Spacing.xs),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.LocationOn,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = stringResource(R.string.gallery_location, coords),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                HorizontalDivider()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.xs, vertical = Spacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (onEdit != null) {
                        PreviewAction(
                            icon = Icons.Outlined.Edit,
                            label = stringResource(R.string.common_edit),
                            onClick = onEdit,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    PreviewAction(
                        icon = Icons.Outlined.SaveAlt,
                        label = stringResource(R.string.save_device),
                        onClick = onSave,
                        modifier = Modifier.weight(1f),
                    )
                    PreviewAction(
                        icon = Icons.Outlined.Share,
                        label = stringResource(R.string.share),
                        onClick = onShare,
                        modifier = Modifier.weight(1f),
                    )
                    PreviewAction(
                        icon = Icons.Outlined.Delete,
                        label = stringResource(R.string.delete),
                        onClick = onDelete,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

/** 下部バーの 1 項目（アイコン＋ラベル縦積み、タップ領域は 48dp 以上）。 */
@Composable
private fun PreviewAction(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color = MaterialTheme.colorScheme.onSurface,
) {
    Column(
        modifier = modifier
            .heightIn(min = 48.dp)
            .clip(MaterialTheme.shapes.small)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = Spacing.sm),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        Icon(icon, contentDescription = null, tint = tint)
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = tint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private val GlassFile.Kind.labelRes: Int
    get() = when (this) {
        GlassFile.Kind.PHOTO -> R.string.filter_photo
        GlassFile.Kind.VIDEO -> R.string.filter_video
        GlassFile.Kind.AUDIO -> R.string.filter_audio
    }

private fun Filter.matches(kind: GlassFile.Kind): Boolean = when (this) {
    Filter.ALL -> true
    Filter.PHOTO -> kind == GlassFile.Kind.PHOTO
    Filter.VIDEO -> kind == GlassFile.Kind.VIDEO
    Filter.AUDIO -> kind == GlassFile.Kind.AUDIO
}

/** 地図アプリで座標を開く（geo: インテント）。対応アプリが無ければ何もしない。 */
private fun openGeoLocation(context: Context, lat: Double, lon: Double) {
    val uri = Uri.parse(String.format(Locale.US, "geo:%.6f,%.6f?q=%.6f,%.6f", lat, lon, lat, lon))
    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, uri)) }
}

/** 外部プレイヤーで開く（動画・音声は全画面プレビューでは再生しない）。 */
private fun playExternal(context: Context, media: LocalMedia): Boolean = try {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", media.file)
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, mimeOf(media))
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(intent)
    true
} catch (e: ActivityNotFoundException) {
    false
} catch (e: Exception) {
    // FileProvider 未設定・権限なし等でも落とさない
    false
}

/** MediaStore の Pictures/DPVR・Movies/DPVR・Music/DPVR へコピーする。 */
private fun saveToMediaStore(context: Context, media: LocalMedia): Boolean {
    val (collection, relative, mime) = when (media.kind) {
        GlassFile.Kind.PHOTO -> Triple(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            "${Environment.DIRECTORY_PICTURES}/DPVR",
            mimeOf(media),
        )
        GlassFile.Kind.VIDEO -> Triple(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            "${Environment.DIRECTORY_MOVIES}/DPVR",
            mimeOf(media),
        )
        GlassFile.Kind.AUDIO -> Triple(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            "${Environment.DIRECTORY_MUSIC}/DPVR",
            mimeOf(media),
        )
    }
    val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, media.file.name)
        put(MediaStore.MediaColumns.MIME_TYPE, mime)
        put(MediaStore.MediaColumns.RELATIVE_PATH, relative)
        put(MediaStore.MediaColumns.IS_PENDING, 1)
    }
    val resolver = context.contentResolver
    val uri = try {
        resolver.insert(collection, values) ?: return false
    } catch (e: Exception) {
        return false
    }
    // 失敗したら IS_PENDING=1 の幽霊行を必ず消す
    return try {
        val out = resolver.openOutputStream(uri)
        if (out == null) {
            resolver.delete(uri, null, null)
            return false
        }
        out.use { media.file.inputStream().use { input -> input.copyTo(it) } }
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        true
    } catch (e: Exception) {
        runCatching { resolver.delete(uri, null, null) }
        false
    }
}

/** 共有（1 件は ACTION_SEND、複数件は ACTION_SEND_MULTIPLE）。失敗時は false を返す。 */
private fun shareItems(context: Context, items: List<LocalMedia>): Boolean {
    if (items.isEmpty()) return false
    return try {
        val authority = "${context.packageName}.fileprovider"
        val uris = ArrayList<Uri>(items.size)
        for (item in items) {
            uris.add(FileProvider.getUriForFile(context, authority, item.file))
        }
        val mime = GallerySelection.shareMimeType(items.map { it.kind })
        val intent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uris[0])
                clipData = ClipData.newRawUri(null, uris[0])
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = mime
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                val clip = ClipData.newRawUri(null, uris[0])
                for (i in 1 until uris.size) {
                    clip.addItem(ClipData.Item(uris[i]))
                }
                clipData = clip
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        context.startActivity(Intent.createChooser(intent, context.getString(R.string.share)))
        true
    } catch (e: Exception) {
        false
    }
}

private fun mimeOf(media: LocalMedia): String = when (media.kind) {
    GlassFile.Kind.PHOTO -> if (media.file.extension.equals("png", true)) "image/png" else "image/jpeg"
    GlassFile.Kind.VIDEO -> "video/mp4"
    GlassFile.Kind.AUDIO -> if (media.file.extension.equals("mp3", true)) "audio/mpeg" else "audio/wav"
}

/** ギャラリー写真を Hermes 添付向けに長辺 1600px 以内の JPEG へ縮小・再圧縮する。 */
internal fun prepareImageForHermes(file: File, maxEdge: Int = 1600): ByteArray? = try {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
    if (maxDim <= 0) {
        null
    } else {
        var sample = 1
        while (maxDim / (sample * 2) >= maxEdge) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
        try {
            ByteArrayOutputStream().use { out ->
                if (bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)) out.toByteArray() else null
            }
        } finally {
            bitmap.recycle()
        }
    }
} catch (_: Exception) {
    null
}
