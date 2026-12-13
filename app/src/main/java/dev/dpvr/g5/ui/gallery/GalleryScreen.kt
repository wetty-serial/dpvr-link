package dev.dpvr.g5.ui.gallery

import dev.dpvr.g5.g5

import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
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
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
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
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import dev.dpvr.g5.ai.GeminiImageClient
import dev.dpvr.g5.ai.GeminiImagePreparer
import dev.dpvr.g5.ai.GeminiImageResult
import dev.dpvr.g5.ai.GeminiStylePreset
import dev.dpvr.g5.ai.GeminiStyleSaver
import dev.dpvr.g5.ai.GeminiStyleTransform
import dev.dpvr.g5.core.SettingsRepository
import io.github.wettyserial.g5.G5Log
import io.github.wettyserial.g5.state.ConnectionState
import dev.dpvr.g5.edit.VideoExportPhase
import dev.dpvr.g5.edit.VideoExportScheduler
import dev.dpvr.g5.edit.VideoExportState
import dev.dpvr.g5.edit.VideoExportStatus
import dev.dpvr.g5.ui.LocalAppNavigate
import dev.dpvr.g5.ui.LocalSnackbarHostState
import dev.dpvr.g5.ui.MediaThumbnail
import dev.dpvr.g5.ui.rememberMediaImageLoader
import dev.dpvr.g5.ui.settings.SettingsRoutes
import io.github.wettyserial.g5.wifi.G5WifiClient
import io.github.wettyserial.g5.wifi.GlassFile
import dev.dpvr.g5.wifi.LocalMedia
import dev.dpvr.g5.wifi.MediaLibrary
import dev.dpvr.g5.wifi.text
import io.github.wettyserial.g5.wifi.progressFraction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import dev.dpvr.g5.ui.theme.Spacing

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
)

/**
 * ギャラリー（設計書 §3 U9）。取得/停止・種別フィルタ・可変幅グリッド・全画面プレビュー
 * （端末保存/共有/削除、写真・動画は編集口）。動画書出の進捗バーと完了時再読込も持つ（設計 §3.1）。
 * 前面の間だけ GlassRepository をポーリングして 0x42 の未取得件数を出す。
 *
 * @param onEditPhoto 写真編集の受け口（§4.1）。null の間はボタンを出したままタップで「準備中」を出す
 * @param onEditVideo 動画編集の受け口（§3.3）。未接続時はタップで「準備中」を出す
 */
@Composable
fun GalleryScreen(
    modifier: Modifier = Modifier,
    onEditPhoto: ((LocalMedia) -> Unit)? = null,
    onEditVideo: ((LocalMedia) -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = LocalSnackbarHostState.current
    val navigate = LocalAppNavigate.current
    val settingsRepository = remember { SettingsRepository.get(context) }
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
    var deleteTarget by remember { mutableStateOf<LocalMedia?>(null) }
    var deleteOnGlasses by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var transformTarget by remember { mutableStateOf<LocalMedia?>(null) }
    var transformPreset by remember { mutableStateOf<GeminiStylePreset?>(null) }
    var transformCustomPrompt by remember { mutableStateOf("") }
    var transforming by remember { mutableStateOf(false) }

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
    // 編集・ライブ録画はグラス側に無いので、未取得件数から除外する（設計 §4.1）
    val pending = remember(glassCount, media) {
        (glassCount - media.count { !it.isEdited && !it.isLiveRecording }).coerceAtLeast(0)
    }
    val fetch = { G5WifiClient.fetchAll(context) }
    fun notify(@androidx.annotation.StringRes message: Int) {
        scope.launch { snackbar.showSnackbar(context.getString(message)) }
    }
    // Gemini のエラーは理由が分からないと直せないので、サーバの説明を添えて長めに出す
    fun notifyGemini(@androidx.annotation.StringRes title: Int, status: Int, serverMessage: String) {
        val text = context.getString(title) + "（" + geminiErrorHint(context, status, serverMessage) + "）"
        scope.launch { snackbar.showSnackbar(text, duration = SnackbarDuration.Long) }
    }
    fun openTransform(item: LocalMedia) {
        if (item.kind != GlassFile.Kind.PHOTO || transforming) return
        preview = null
        transformPreset = null
        transformCustomPrompt = ""
        transformTarget = item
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
        ),
        onFetch = fetch,
        onStop = { G5WifiClient.stop() },
        onFilter = { filter = it },
        onCancelExport = {
            VideoExportScheduler.cancel(context)
            VideoExportStatus.clear()
        },
        onOpen = { preview = it },
        onTransform = ::openTransform,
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
            onTransform = if (item.kind == GlassFile.Kind.PHOTO) {
                { openTransform(item) }
            } else {
                null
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
                if (!share(context, item)) notify(R.string.failed)
            },
            onDelete = {
                deleteOnGlasses = false
                deleteTarget = item
            },
        )
    }

    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { if (!deleting) deleteTarget = null },
            properties = DialogProperties(dismissOnBackPress = !deleting, dismissOnClickOutside = !deleting),
            title = { Text(stringResource(R.string.delete)) },
            text = {
                Column {
                    Text(stringResource(R.string.delete_message))
                    // グラス側に無いファイル（編集・ライブ録画）と未接続・転送中は選択肢を出さない
                    if (!target.isEdited && !target.isLiveRecording && connected && !transferring) {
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
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (deleting) return@TextButton
                        deleting = true
                        val glasses = deleteOnGlasses
                        scope.launch {
                            // 端末側の削除は IO。失敗したらグラス削除は行わず失敗を出す
                            val ok = try {
                                withContext(Dispatchers.IO) { target.file.delete() }
                            } finally {
                                deleting = false
                            }
                            if (ok && glasses) {
                                G5WifiClient.deleteOnGlasses(context, MediaLibrary.remotePath(target.file.name))
                            }
                            deleteTarget = null
                            preview = null
                            refresh++
                            notify(if (ok) R.string.delete_done else R.string.failed)
                        }
                    },
                    enabled = !deleting,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }, enabled = !deleting) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    transformTarget?.let { target ->
        StyleTransformSheet(
            media = target,
            loader = loader,
            selectedPreset = transformPreset,
            customPrompt = transformCustomPrompt,
            running = transforming,
            onSelectPreset = { transformPreset = it },
            onCustomPromptChange = { transformCustomPrompt = it },
            onDismiss = { if (!transforming) transformTarget = null },
            onTransform = {
                if (transforming) return@StyleTransformSheet
                val prompt = GeminiStyleTransform.buildPrompt(transformPreset, transformCustomPrompt)
                    ?: return@StyleTransformSheet
                transforming = true
                scope.launch {
                    try {
                        val settings = settingsRepository.current()
                        if (settings.geminiApiKey.isBlank()) {
                            transformTarget = null
                            val action = snackbar.showSnackbar(
                                message = context.getString(R.string.style_transform_error_no_key),
                                actionLabel = context.getString(R.string.common_settings),
                                duration = SnackbarDuration.Long,
                            )
                            if (action == SnackbarResult.ActionPerformed) {
                                navigate(SettingsRoutes.AI)
                            }
                            return@launch
                        }
                        val prepared = try {
                            withContext(Dispatchers.IO) { GeminiImagePreparer.prepare(target.file) }
                        } catch (e: Exception) {
                            G5Log.i("GEMINI prepare failed: ${e.javaClass.simpleName}")
                            transformTarget = null
                            notify(R.string.style_transform_error_failed)
                            return@launch
                        }
                        val client = GeminiImageClient(
                            apiKey = settings.geminiApiKey,
                            model = settings.geminiImageModel,
                        )
                        when (val result = client.transformImage(prepared.bytes, prepared.mimeType, prompt)) {
                            is GeminiImageResult.Success -> {
                                val saved = runCatching {
                                    withContext(Dispatchers.IO) {
                                        GeminiStyleSaver.save(context, target.file, result.imageBytes, result.mimeType)
                                    }
                                }.isSuccess
                                transformTarget = null
                                if (saved) {
                                    refresh++
                                    notify(R.string.style_transform_done)
                                } else {
                                    notify(R.string.edit_save_failed)
                                }
                            }
                            is GeminiImageResult.Error.ApiKeyMissing -> {
                                transformTarget = null
                                val action = snackbar.showSnackbar(
                                    message = context.getString(R.string.style_transform_error_no_key),
                                    actionLabel = context.getString(R.string.common_settings),
                                    duration = SnackbarDuration.Long,
                                )
                                if (action == SnackbarResult.ActionPerformed) {
                                    navigate(SettingsRoutes.AI)
                                }
                            }
                            is GeminiImageResult.Error.QuotaExceeded -> {
                                G5Log.i("GEMINI quota exceeded: HTTP ${result.httpStatus} ${result.message.take(500)}")
                                transformTarget = null
                                notifyGemini(R.string.style_transform_error_quota, result.httpStatus, result.message)
                            }
                            is GeminiImageResult.Error.NoImageReturned -> {
                                G5Log.i("GEMINI no image returned")
                                transformTarget = null
                                notify(R.string.style_transform_error_no_image)
                            }
                            is GeminiImageResult.Error.NetworkError -> {
                                G5Log.i("GEMINI network error")
                                transformTarget = null
                                notify(R.string.style_transform_error_network)
                            }
                            is GeminiImageResult.Error.HttpError -> {
                                G5Log.i("GEMINI http error: HTTP ${result.httpStatus} ${result.message.take(500)}")
                                transformTarget = null
                                notifyGemini(R.string.style_transform_error_failed, result.httpStatus, result.message)
                            }
                            is GeminiImageResult.Error.ParseError,
                            is GeminiImageResult.Error.InvalidInput,
                            -> {
                                G5Log.i("GEMINI error: ${result.javaClass.simpleName}")
                                transformTarget = null
                                notify(R.string.style_transform_error_failed)
                            }
                        }
                    } finally {
                        transforming = false
                    }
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
    onTransform: (LocalMedia) -> Unit = {},
) {
    Column(modifier = modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.lg, vertical = Spacing.sm),
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 転送中は取得を無効化し停止だけを出す（排他）
            Button(onClick = onFetch, enabled = state.connected && !state.transferring) {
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
            if (state.transferring) {
                OutlinedButton(onClick = onStop) { Text(stringResource(R.string.gallery_stop)) }
            }
        }
        TransferProgress(transfer = state.transfer, onRetry = onFetch, retryEnabled = state.connected)
        if (state.export != null) {
            ExportProgress(state = state.export, onCancel = onCancelExport)
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg, vertical = Spacing.sm),
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
        ) {
            Filter.entries.forEach { f ->
                FilterChip(
                    selected = state.filter == f,
                    onClick = { onFilter(f) },
                    label = { Text(stringResource(f.labelRes)) },
                )
            }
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
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm),
            ) {
                items(state.media, key = { it.file.absolutePath }) { item ->
                    MediaCell(
                        media = item,
                        loader = loader,
                        exportPercent = state.export?.takeIf { it.sourceName == item.file.name }?.percent,
                        onClick = { onOpen(item) },
                        onLongClick = if (item.kind == GlassFile.Kind.PHOTO) {
                            { onTransform(item) }
                        } else {
                            null
                        },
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
) {
    val description = "${stringResource(media.kind.labelRes)} ${media.file.name}"
    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .clip(MaterialTheme.shapes.small)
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
        if (media.kind == GlassFile.Kind.VIDEO) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .background(Color.Black.copy(alpha = 0.54f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Filled.PlayArrow,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(24.dp),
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
                    .align(Alignment.TopEnd)
                    .padding(Spacing.xs),
            ) { Text("$exportPercent%") }
        }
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
    onTransform: (() -> Unit)? = null,
    onDismiss: () -> Unit,
    onPlay: () -> Unit,
    onSave: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
) {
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
                    if (onTransform != null) {
                        PreviewAction(
                            icon = Icons.Outlined.AutoAwesome,
                            label = stringResource(R.string.style_transform_action),
                            onClick = onTransform,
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

/** 共有。共有先が無い・FileProvider が引けない等でも落とさない（false で通知側が失敗を出す）。 */
private fun share(context: Context, media: LocalMedia): Boolean = try {
    val uri: Uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", media.file)
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = mimeOf(media)
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(intent, context.getString(R.string.share)))
    true
} catch (e: Exception) {
    false
}

private fun mimeOf(media: LocalMedia): String = when (media.kind) {
    GlassFile.Kind.PHOTO -> if (media.file.extension.equals("png", true)) "image/png" else "image/jpeg"
    GlassFile.Kind.VIDEO -> "video/mp4"
    GlassFile.Kind.AUDIO -> if (media.file.extension.equals("mp3", true)) "audio/mpeg" else "audio/wav"
}

/** Gemini のエラー本文から利用者向けの短い理由を作る（無料枠の画像生成不可・キー不正など）。 */
internal fun geminiErrorHint(context: android.content.Context, status: Int, message: String): String {
    val m = message.lowercase()
    return when {
        "limit: 0" in m || "free_tier" in m || "free tier" in m -> context.getString(R.string.style_transform_hint_free_tier)
        status == 400 && "api key" in m || status == 401 || status == 403 -> context.getString(R.string.style_transform_hint_key)
        status == 404 || "not found" in m -> context.getString(R.string.style_transform_hint_model)
        status == 429 -> context.getString(R.string.style_transform_hint_retry)
        else -> "HTTP $status " + message.take(60)
    }
}
