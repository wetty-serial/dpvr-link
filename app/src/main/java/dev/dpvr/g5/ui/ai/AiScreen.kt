package dev.dpvr.g5.ui.ai

import dev.dpvr.g5.ai.HermesProfile
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.RadioButton
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TextField
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenu
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.History
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.provider.Settings as AndroidSettings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.AddPhotoAlternate
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.dpvr.g5.R
import dev.dpvr.g5.ai.ChatMessage
import dev.dpvr.g5.ai.ChatRole
import dev.dpvr.g5.ai.LiveSpeaker
import dev.dpvr.g5.ai.LiveTranscriptFragment
import dev.dpvr.g5.ai.LiveVoiceState
import dev.dpvr.g5.ai.VoiceTurnState
import dev.dpvr.g5.core.AiMode
import dev.dpvr.g5.ui.LocalAppNavigate
import dev.dpvr.g5.ui.LocalSnackbarHostState
import dev.dpvr.g5.ui.settings.SettingsRoutes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import dev.dpvr.g5.ui.theme.Spacing

/**
 * AI 画面（設計 §4.2-4・§7.4）。上部にセッションタイトルとモード、新規・履歴・ID コピー。
 * 中央に会話（ストリーミング追従）、下部にテキスト入力・画像添付・送信と音声入力 FAB。
 *
 * Snackbar は共通の [LocalSnackbarHostState]、設定導線は [LocalAppNavigate] を使う（§3 U10-①⑤）。
 * [onOpenSettings] は AppScaffold 互換のために残しているフォールバック口。
 */
@Suppress("UNUSED_PARAMETER")
@Composable
fun AiScreen(modifier: Modifier = Modifier, onOpenSettings: () -> Unit = {}) {
    val context = LocalContext.current
    val viewModel: AiViewModel = viewModel(factory = AiViewModel.factory(context))
    val chat by viewModel.chat.collectAsStateWithLifecycle()
    val voiceState by viewModel.voice.collectAsStateWithLifecycle()
    val configured by viewModel.configured.collectAsStateWithLifecycle()
    val aiMode by viewModel.aiMode.collectAsStateWithLifecycle()
    val liveState by viewModel.live.collectAsStateWithLifecycle()
    val captions by viewModel.captions.collectAsStateWithLifecycle()
    val muted by viewModel.muted.collectAsStateWithLifecycle()
    val profile by viewModel.profile.collectAsStateWithLifecycle()
    val hermes by viewModel.hermes.collectAsStateWithLifecycle()
    var showProfiles by rememberSaveable { mutableStateOf(false) }

    val clipboard = LocalClipboardManager.current
    val snackbar = LocalSnackbarHostState.current
    val navigate = LocalAppNavigate.current
    val scope = rememberCoroutineScope()
    val copied = stringResource(R.string.ai_snack_id_copied)
    val noId = stringResource(R.string.ai_snack_no_id)
    val micDenied = stringResource(R.string.ai_snack_mic_denied)
    val textRequired = stringResource(R.string.ai_snack_text_required)
    var showHistory by rememberSaveable { mutableStateOf(false) }
    var draft by rememberSaveable { mutableStateOf("") }

    LaunchedEffect(chat.error) {
        // 詳細（HTTP ステータス・サーバー文言）を捨てずにそのまま出す（P2-07）。
        chat.error?.let { message ->
            snackbar.showSnackbar(message)
            viewModel.clearError()
        }
    }

    val copyId: (String?) -> Unit = { id ->
        val target = id ?: viewModel.storedId()
        if (target.isNullOrBlank()) {
            scope.launch { snackbar.showSnackbar(noId) }
        } else {
            clipboard.setText(AnnotatedString(target))
            scope.launch { snackbar.showSnackbar(copied) }
        }
    }

    val active = voiceState !is VoiceTurnState.Idle && voiceState !is VoiceTurnState.Error
    // 権限許可後に実行する操作（音声入力とライブ開始で共用する）。
    var pendingMicAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val action = pendingMicAction
        pendingMicAction = null
        if (granted) {
            action?.invoke()
        } else {
            scope.launch {
                val result = snackbar.showSnackbar(
                    message = micDenied,
                    actionLabel = context.getString(R.string.setup_app_settings),
                )
                if (result == SnackbarResult.ActionPerformed) {
                    runCatching {
                        context.startActivity(
                            Intent(
                                AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                android.net.Uri.fromParts("package", context.packageName, null),
                            ),
                        )
                    }
                }
            }
        }
    }
    // RECORD_AUDIO を確認してから実行する（§3 U10-⑥: ライブ開始も同じ関門を通す）。
    val withMic: (() -> Unit) -> Unit = { action ->
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            action()
        } else {
            pendingMicAction = action
            micLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    val onVoice: () -> Unit = { if (active) viewModel.voiceToggle() else withMic { viewModel.voiceToggle() } }

    val openAiSettings: () -> Unit = { navigate(SettingsRoutes.AI) }

    AiScreenContent(
        state = AiUiState(
            title = chat.title,
            configured = configured,
            mode = aiMode,
            messages = chat.messages,
            streaming = chat.streaming,
            pendingImage = chat.pendingImage,
            extraPendingImages = chat.extraPendingImages,
            voiceState = voiceState,
            liveState = liveState,
            captions = captions,
            muted = muted,
            profile = profile,
            hermes = hermes,
        ),
        draft = draft,
        actions = AiActions(
            onNew = { viewModel.newSession() },
            onHistory = { showHistory = true },
            onCopyId = { copyId(null) },
            onToggleMode = { viewModel.toggleAiMode() },
            onPickProfile = { showProfiles = true },
            onOpenSettings = openAiSettings,
            onDraftChange = { draft = it },
            onSend = {
                val body = draft.trim()
                when {
                    body.isNotEmpty() -> {
                        viewModel.send(body)
                        draft = ""
                    }
                    // 画像だけでは送信できない（Hermes は空プロンプトを拒否する）。
                    else -> scope.launch { snackbar.showSnackbar(textRequired) }
                }
            },
            onAttach = { viewModel.attachImage() },
            onClearImage = { viewModel.clearPendingImage() },
            onRemoveImageAt = { viewModel.removePendingImageAt(it) },
            onVoice = onVoice,
            onLiveStart = { withMic { viewModel.liveStart() } },
            onLiveStop = { viewModel.liveStop() },
            onLiveMute = { viewModel.liveMute(it) },
        ),
        modifier = modifier,
    )

    if (showProfiles) {
        ProfileDialog(
            current = profile,
            load = { viewModel.profiles() },
            onPick = { name ->
                showProfiles = false
                if (name != profile) viewModel.setProfile(name)
            },
            onDismiss = { showProfiles = false },
        )
    }

    if (showHistory) {
        HistorySheet(
            load = { viewModel.history() },
            onResume = { session ->
                showHistory = false
                viewModel.resume(session.id, session.title?.takeIf { it.isNotBlank() } ?: session.preview.orEmpty())
            },
            onCopy = { copyId(it) },
            onDismiss = { showHistory = false },
        )
    }

}

/** AI 画面の表示状態。スクリーンショットと Preview のために Composable から状態を切り離す。 */
internal data class AiUiState(
    val title: String = "",
    val configured: Boolean = true,
    val mode: AiMode = AiMode.CHAINED,
    val messages: List<ChatMessage> = emptyList(),
    val streaming: Boolean = false,
    val pendingImage: ByteArray? = null,
    val voiceState: VoiceTurnState = VoiceTurnState.Idle,
    val liveState: LiveVoiceState = LiveVoiceState.Idle,
    val captions: List<LiveTranscriptFragment> = emptyList(),
    val muted: Boolean = false,
    /** 会話相手のプロファイル名（空 = 既定）。 */
    val profile: String = "",
    /** Hermes 方式か。false（OpenAI 互換）ではライブ・プロファイル切替・ID コピーを出さない。 */
    val hermes: Boolean = true,
    val extraPendingImages: List<ByteArray> = emptyList(),
) {
    /** 添付待ちの全画像。 */
    val allPendingImages: List<ByteArray>
        get() = buildList {
            pendingImage?.let(::add)
            addAll(extraPendingImages)
        }
}

/** AI 画面の操作。画面外（ViewModel）への副作用はここに集める。 */
internal data class AiActions(
    val onPickProfile: () -> Unit = {},
    val onNew: () -> Unit = {},
    val onHistory: () -> Unit = {},
    val onCopyId: () -> Unit = {},
    val onToggleMode: () -> Unit = {},
    val onOpenSettings: () -> Unit = {},
    val onDraftChange: (String) -> Unit = {},
    val onSend: () -> Unit = {},
    val onAttach: () -> Unit = {},
    val onClearImage: () -> Unit = {},
    val onRemoveImageAt: (Int) -> Unit = {},
    val onVoice: () -> Unit = {},
    val onLiveStart: () -> Unit = {},
    val onLiveStop: () -> Unit = {},
    val onLiveMute: (Boolean) -> Unit = {},
)

/** 状態を受け取る AI 画面本体（ヘッダ・会話・入力）。 */
@Composable
internal fun AiScreenContent(
    state: AiUiState,
    draft: String,
    actions: AiActions,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxSize().imePadding()) {
        SessionHeader(
            title = state.title,
            profile = state.profile,
            onPickProfile = actions.onPickProfile,
            aiMode = state.mode,
            // 未設定（接続先未設定）では新規・履歴・ID コピーは必ず失敗するので押させない（P2-07）。
            enabled = state.configured,
            onNew = actions.onNew,
            onHistory = actions.onHistory,
            onCopyId = actions.onCopyId,
            onToggleMode = actions.onToggleMode,
            hermes = state.hermes,
        )
        if (!state.configured) {
            UnconfiguredState(onOpenSettings = actions.onOpenSettings)
        } else if (state.mode == AiMode.LIVE) {
            LivePane(
                state = state.liveState,
                captions = state.captions,
                muted = state.muted,
                pendingImage = state.pendingImage,
                onStart = actions.onLiveStart,
                onStop = actions.onLiveStop,
                onMute = actions.onLiveMute,
                onAttach = actions.onAttach,
                onClearImage = actions.onClearImage,
                modifier = Modifier.weight(1f),
            )
        } else {
            MessageList(
                messages = state.messages,
                streaming = state.streaming,
                modifier = Modifier.weight(1f),
            )
            Composer(
                draft = draft,
                onDraftChange = actions.onDraftChange,
                pendingImages = state.allPendingImages,
                streaming = state.streaming,
                onAttach = actions.onAttach,
                onRemoveImageAt = actions.onRemoveImageAt,
                onSend = actions.onSend,
                voiceState = state.voiceState,
                onVoice = actions.onVoice,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SessionHeader(
    title: String,
    profile: String,
    onPickProfile: () -> Unit,
    aiMode: AiMode,
    enabled: Boolean,
    onNew: () -> Unit,
    onHistory: () -> Unit,
    onCopyId: () -> Unit,
    onToggleMode: () -> Unit,
    hermes: Boolean,
) {
    var menu by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        // M3 の小さい上部バー: 題名 + 履歴・新規・その他（ID コピー）
        Row(
            modifier = Modifier.fillMaxWidth().height(64.dp).padding(start = 16.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 題名の下に会話相手（プロファイル）。押すと切替
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clickable(enabled = enabled && hermes, onClick = onPickProfile),
            ) {
                Text(
                    text = title.ifBlank { stringResource(R.string.ai_title_default) },
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = profile.ifBlank { stringResource(R.string.ai_profile_default) },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (hermes) {
                        Icon(
                            Icons.Filled.ArrowDropDown,
                            contentDescription = stringResource(R.string.ai_profile_pick),
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
            IconButton(onClick = onHistory, enabled = enabled) {
                Icon(Icons.Outlined.History, contentDescription = stringResource(R.string.ai_action_history))
            }
            IconButton(onClick = onNew, enabled = enabled) {
                Icon(Icons.Outlined.Edit, contentDescription = stringResource(R.string.ai_action_new))
            }
            if (hermes) Box {
                IconButton(onClick = { menu = true }, enabled = enabled) {
                    Icon(Icons.Filled.MoreVert, contentDescription = null)
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.ai_action_copy_id)) },
                        leadingIcon = { Icon(Icons.Outlined.ContentCopy, contentDescription = null) },
                        onClick = { menu = false; onCopyId() },
                    )
                }
            }
        }
        // §3 U10-②: 音声入力 ⇔ ライブの切替（設定へ永続化）。今のモードが常に見える分割ボタンにする
        if (hermes) SingleChoiceSegmentedButtonRow(
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 8.dp),
        ) {
            val modes = listOf(AiMode.CHAINED, AiMode.LIVE)
            modes.forEachIndexed { index, mode ->
                SegmentedButton(
                    selected = aiMode == mode,
                    onClick = { if (aiMode != mode) onToggleMode() },
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = modes.size),
                    icon = {
                        Icon(
                            imageVector = if (mode == AiMode.LIVE) Icons.Filled.GraphicEq else Icons.Filled.Mic,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    },
                    label = { Text(stringResource(if (mode == AiMode.LIVE) R.string.ai_mode_live else R.string.ai_mode_voice)) },
                )
            }
        }
    }
}

@Composable
private fun UnconfiguredState(onOpenSettings: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(Spacing.xl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = stringResource(R.string.ai_empty_unconfigured),
            style = MaterialTheme.typography.titleMedium,
        )
        Spacer(Modifier.height(Spacing.md))
        Button(onClick = onOpenSettings) {
            Icon(Icons.Outlined.Settings, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.size(Spacing.sm))
            Text(stringResource(R.string.ai_action_settings))
        }
    }
}

@Composable
private fun MessageList(messages: List<ChatMessage>, streaming: Boolean, modifier: Modifier = Modifier) {
    // §3 U10-③: 会話 0 件でも空白にせず、アイコンと `会話開始` を出す。
    if (messages.isEmpty()) {
        EmptyConversation(modifier)
        return
    }
    val listState = rememberLazyListState()
    val lastText = messages.lastOrNull()?.text
    LaunchedEffect(messages.size, lastText, streaming) {
        // ストリーミング中は毎デルタで追従するので、アニメーションせず即時スクロール
        if (streaming) listState.scrollToItem(messages.lastIndex) else listState.animateScrollToItem(messages.lastIndex)
    }
    LazyColumn(
        modifier = modifier.fillMaxWidth().padding(horizontal = Spacing.lg),
        state = listState,
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(vertical = 8.dp),
    ) {
        items(messages, key = { it.id }) { message -> MessageBubble(message) }
    }
}

@Composable
private fun EmptyConversation(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.fillMaxSize().padding(Spacing.xl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = Icons.Filled.AutoAwesome,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(40.dp),
        )
        Spacer(Modifier.height(Spacing.sm))
        Text(
            text = stringResource(R.string.ai_empty_start),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun MessageBubble(message: ChatMessage) {
    val fromUser = message.role == ChatRole.USER
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (fromUser) Arrangement.End else Arrangement.Start,
    ) {
        Surface(
            color = if (fromUser) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = if (fromUser) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
            // 送り手側の下角だけ小さくして向きを示す
            shape = if (fromUser) {
                RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomEnd = 4.dp, bottomStart = 20.dp)
            } else {
                RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomEnd = 20.dp, bottomStart = 4.dp)
            },
            modifier = Modifier.widthIn(max = 320.dp),
        ) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                if (message.text.isNotBlank()) {
                    Text(text = message.text, style = MaterialTheme.typography.bodyLarge)
                }
                val images = message.allImages
                if (images.isNotEmpty()) {
                    Spacer(Modifier.height(Spacing.sm))
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
                    ) {
                        images.forEach { bytes ->
                            val bitmap = rememberDecodedBitmap(bytes, 120.dp)
                            if (bitmap != null) {
                                Image(
                                    bitmap = bitmap,
                                    contentDescription = stringResource(R.string.ai_image_description),
                                    modifier = Modifier.size(120.dp).clip(RoundedCornerShape(8.dp)),
                                    contentScale = ContentScale.Crop,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 添付 JPEG を UI スレッドでデコードしない（§3 U10-⑦）。[Dispatchers.Default] で
 * 表示サイズ程度へ inSampleSize 縮小して復号し、結果をキャッシュする。
 */
@Composable
private fun rememberDecodedBitmap(bytes: ByteArray, maxEdge: Dp): ImageBitmap? {
    val maxEdgePx = with(LocalDensity.current) { maxEdge.roundToPx().coerceAtLeast(1) }
    val bitmap by produceState<ImageBitmap?>(initialValue = null, key1 = bytes, key2 = maxEdgePx) {
        value = withContext(Dispatchers.Default) {
            decodeSampledBitmap(bytes, maxEdgePx)
        }
    }
    return bitmap
}

private fun decodeSampledBitmap(bytes: ByteArray, maxEdgePx: Int): ImageBitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
    var sample = 1
    if (maxDim > 0) {
        while (maxDim / (sample * 2) >= maxEdgePx) sample *= 2
    }
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.asImageBitmap()
}

@Composable
private fun Composer(
    draft: String,
    onDraftChange: (String) -> Unit,
    pendingImages: List<ByteArray>,
    streaming: Boolean,
    onAttach: () -> Unit,
    onRemoveImageAt: (Int) -> Unit,
    onSend: () -> Unit,
    voiceState: VoiceTurnState,
    onVoice: () -> Unit,
) {
    val active = voiceState !is VoiceTurnState.Idle && voiceState !is VoiceTurnState.Error
    Surface(color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 12.dp)) {
            if (pendingImages.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(bottom = Spacing.sm),
                    horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    pendingImages.forEachIndexed { index, bytes ->
                        val bitmap = rememberDecodedBitmap(bytes, 56.dp)
                        if (bitmap != null) {
                            Box(modifier = Modifier.size(56.dp)) {
                                Image(
                                    bitmap = bitmap,
                                    contentDescription = stringResource(R.string.ai_image_description),
                                    modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(8.dp)),
                                    contentScale = ContentScale.Crop,
                                )
                                // §3 U10-④: 添付の個別取消。
                                IconButton(
                                    onClick = { onRemoveImageAt(index) },
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .size(24.dp)
                                        .background(
                                            MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
                                            CircleShape,
                                        ),
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Close,
                                        contentDescription = stringResource(R.string.ai_attach_remove),
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
            // 待機中は何も出さない。聴取・変換・応答中とエラーだけ 1 行で示す
            if (voiceState !is VoiceTurnState.Idle) {
                Text(
                    text = voiceStatusText(voiceState),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (voiceState is VoiceTurnState.Error) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                    modifier = Modifier.padding(start = 12.dp, bottom = 6.dp),
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = RoundedCornerShape(28.dp),
                    modifier = Modifier.weight(1f).heightIn(min = 56.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 4.dp)) {
                        IconButton(onClick = onAttach) {
                            Icon(Icons.Outlined.AddPhotoAlternate, contentDescription = stringResource(R.string.ai_action_attach))
                        }
                        TextField(
                            value = draft,
                            onValueChange = onDraftChange,
                            modifier = Modifier.weight(1f),
                            placeholder = { Text(stringResource(R.string.ai_input_hint)) },
                            maxLines = 4,
                            colors = TextFieldDefaults.colors(
                                focusedContainerColor = Color.Transparent,
                                unfocusedContainerColor = Color.Transparent,
                                disabledContainerColor = Color.Transparent,
                                focusedIndicatorColor = Color.Transparent,
                                unfocusedIndicatorColor = Color.Transparent,
                                disabledIndicatorColor = Color.Transparent,
                            ),
                        )
                        if (draft.isNotBlank() || pendingImages.isNotEmpty()) {
                            IconButton(onClick = onSend, enabled = !streaming) {
                                Icon(Icons.AutoMirrored.Filled.Send, contentDescription = stringResource(R.string.ai_action_send))
                            }
                        }
                    }
                }
                // 音声入力（話して送る）。動作中は停止ボタンになる
                FilledIconButton(
                    onClick = onVoice,
                    modifier = Modifier.size(56.dp),
                    shape = CircleShape,
                ) {
                    Icon(
                        imageVector = if (active) Icons.Filled.Stop else Icons.Filled.Mic,
                        contentDescription = stringResource(if (active) R.string.ai_action_stop else R.string.ai_action_voice),
                    )
                }
            }
        }
    }
}

/**
 * ライブモード（設計 §4.2-4・§7.5）。中央に状態インジケータ、下にリアルタイム字幕、
 * 下部に開始/終了・ミュート・画像添付。
 */
@Composable
private fun LivePane(
    state: LiveVoiceState,
    captions: List<LiveTranscriptFragment>,
    muted: Boolean,
    pendingImage: ByteArray?,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onMute: (Boolean) -> Unit,
    onAttach: () -> Unit,
    onClearImage: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val active = state.active
    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.sm),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            LiveStatusIndicator(state)
            if (state is LiveVoiceState.Error) {
                Spacer(Modifier.height(Spacing.sm))
                Text(
                    text = state.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        LiveCaptions(captions, Modifier.weight(1.2f))
        pendingImage?.let { bytes ->
            val bitmap = rememberDecodedBitmap(bytes, 48.dp)
            if (bitmap != null) {
                Row(Modifier.fillMaxWidth().padding(vertical = Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
                    Image(
                        bitmap = bitmap,
                        contentDescription = stringResource(R.string.ai_image_description),
                        modifier = Modifier.size(48.dp).clip(RoundedCornerShape(8.dp)),
                        contentScale = ContentScale.Crop,
                    )
                    Spacer(Modifier.size(Spacing.sm))
                    Text(stringResource(R.string.ai_live_attach_pending), style = MaterialTheme.typography.labelMedium)
                    Spacer(Modifier.weight(1f))
                    IconButton(onClick = onClearImage) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = stringResource(R.string.ai_attach_remove),
                        )
                    }
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Button(onClick = if (active) onStop else onStart) {
                Icon(
                    imageVector = if (active) Icons.Filled.Stop else Icons.Filled.Mic,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.size(Spacing.sm))
                Text(stringResource(if (active) R.string.ai_live_action_stop else R.string.ai_live_action_start))
            }
            Spacer(Modifier.size(Spacing.lg))
            IconToggleButton(checked = muted, onCheckedChange = onMute, enabled = active) {
                Icon(
                    imageVector = if (muted) Icons.Filled.MicOff else Icons.Filled.Mic,
                    contentDescription = stringResource(
                        if (muted) R.string.ai_live_action_unmute else R.string.ai_live_action_mute,
                    ),
                )
            }
            IconButton(onClick = onAttach) {
                Icon(Icons.Outlined.AddPhotoAlternate, contentDescription = stringResource(R.string.ai_live_action_attach))
            }
        }
    }
}

@Composable
private fun LiveStatusIndicator(state: LiveVoiceState) {
    val colors = MaterialTheme.colorScheme
    val container = when (state) {
        is LiveVoiceState.Listening -> colors.primaryContainer
        is LiveVoiceState.Responding -> colors.tertiaryContainer
        is LiveVoiceState.Delegating -> colors.secondaryContainer
        is LiveVoiceState.Error -> colors.errorContainer
        else -> colors.surfaceContainerHigh
    }
    val content = when (state) {
        is LiveVoiceState.Error -> colors.onErrorContainer
        is LiveVoiceState.Listening -> colors.onPrimaryContainer
        is LiveVoiceState.Responding -> colors.onTertiaryContainer
        is LiveVoiceState.Delegating -> colors.onSecondaryContainer
        else -> colors.onSurfaceVariant
    }
    // §3 U10-⑥: 接続中・委任処理中は処理中であることを外周のリングで示す。
    val busy = state is LiveVoiceState.Connecting || state is LiveVoiceState.Delegating
    Box(contentAlignment = Alignment.Center) {
        if (busy) {
            CircularProgressIndicator(modifier = Modifier.size(128.dp), strokeWidth = 3.dp)
        }
        Surface(shape = CircleShape, color = container, contentColor = content, modifier = Modifier.size(112.dp)) {
            Box(contentAlignment = Alignment.Center) {
                Text(text = liveStatusLabel(state), style = MaterialTheme.typography.titleLarge)
            }
        }
    }
}

@Composable
private fun liveStatusLabel(state: LiveVoiceState): String = stringResource(
    when (state) {
        is LiveVoiceState.Connecting -> R.string.ai_live_state_connecting
        is LiveVoiceState.Listening -> R.string.ai_live_state_listening
        is LiveVoiceState.Responding -> R.string.ai_live_state_responding
        is LiveVoiceState.Delegating -> R.string.ai_live_state_delegating
        is LiveVoiceState.Error -> R.string.ai_live_state_error
        is LiveVoiceState.Idle -> R.string.ai_live_state_idle
    },
)

/** 字幕は直近の発話だけを吹き出しで示す（追従スクロール）。 */
@Composable
private fun LiveCaptions(captions: List<LiveTranscriptFragment>, modifier: Modifier = Modifier) {
    val listState = rememberLazyListState()
    val shown = remember(captions) { captions.takeLast(12) }
    LaunchedEffect(shown.size, shown.lastOrNull()?.text) {
        if (shown.isNotEmpty()) listState.scrollToItem(shown.lastIndex)
    }
    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        state = listState,
        verticalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        items(shown) { fragment ->
            val fromUser = fragment.speaker == LiveSpeaker.USER
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = if (fromUser) Arrangement.End else Arrangement.Start,
            ) {
                Surface(
                    color = if (fromUser) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                    contentColor = if (fromUser) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.widthIn(max = 300.dp),
                ) {
                    Text(
                        text = fragment.text,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm),
                    )
                }
            }
        }
    }
}

@Composable
private fun voiceStatusText(state: VoiceTurnState): String = when (state) {
    // 失敗理由（マイク権限・HTTP・タイムアウト等）を捨てずに出す（P2-07）。
    is VoiceTurnState.Error -> state.message.ifBlank { stringResource(R.string.ai_status_error) }
    is VoiceTurnState.Idle -> stringResource(R.string.ai_status_idle)
    is VoiceTurnState.Listening -> stringResource(R.string.ai_status_listening)
    is VoiceTurnState.Transcribing -> stringResource(R.string.ai_status_transcribing)
    is VoiceTurnState.Thinking -> stringResource(R.string.ai_status_thinking)
    is VoiceTurnState.Speaking -> stringResource(R.string.ai_status_speaking)
}

/** 会話相手のプロファイルを選ぶダイアログ。開いたときに一覧を取り直す。 */
@Composable
private fun ProfileDialog(
    current: String,
    load: suspend () -> List<HermesProfile>?,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val profiles by produceState<List<HermesProfile>?>(initialValue = null) { value = load() ?: emptyList() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.ai_profile_pick)) },
        text = {
            val list = profiles
            when {
                list == null -> CircularProgressIndicator()
                list.isEmpty() -> Text(stringResource(R.string.ai_profile_load_failed))
                else -> Column(Modifier.verticalScroll(rememberScrollState())) {
                    list.forEach { p ->
                        val selected = p.name == current || (current.isBlank() && p.isDefault)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 56.dp)
                                .clickable { onPick(if (p.isDefault) "" else p.name) },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = selected, onClick = null)
                            Spacer(Modifier.size(12.dp))
                            Column {
                                Text(p.displayName.ifBlank { p.name }, style = MaterialTheme.typography.bodyLarge)
                                p.model?.takeIf { it.isNotBlank() }?.let {
                                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.ai_profile_close)) } },
    )
}

