package dev.dpvr.g5.ui.edit

import android.graphics.Bitmap
import android.graphics.Paint as AndroidPaint
import android.graphics.RectF
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.Compare
import androidx.compose.material.icons.outlined.Crop
import androidx.compose.material.icons.outlined.FilterVintage
import androidx.compose.material.icons.outlined.RotateRight
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.dpvr.g5.R
import dev.dpvr.g5.edit.AutoEnhance
import dev.dpvr.g5.edit.CropRect
import dev.dpvr.g5.edit.EditHistory
import dev.dpvr.g5.edit.FilterPreset
import dev.dpvr.g5.edit.PhotoAnalyzer
import dev.dpvr.g5.edit.PhotoEditGeometry
import dev.dpvr.g5.edit.PhotoEditParams
import dev.dpvr.g5.edit.PhotoExportResult
import dev.dpvr.g5.edit.PhotoExporter
import dev.dpvr.g5.edit.PhotoShader
import dev.dpvr.g5.ui.LocalSnackbarHostState
import dev.dpvr.g5.wifi.MediaLibrary
import java.io.File
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import dev.dpvr.g5.ui.theme.Spacing

/** 下部タブ（設計 §3.2）。 */
private enum class EditTool(@StringRes val label: Int, val icon: ImageVector) {
    ADJUST(R.string.edit_adjust, Icons.Outlined.Tune),
    FILTER(R.string.edit_filter, Icons.Outlined.FilterVintage),
    ROTATE(R.string.edit_rotate, Icons.Outlined.RotateRight),
    CROP(R.string.edit_crop, Icons.Outlined.Crop),
}

/** 切抜比率のチップ（null = 自由）。値は画素アスペクト（幅/高さ）。 */
private data class CropRatio(@StringRes val label: Int, val value: Float?)

private val CROP_RATIOS = listOf(
    CropRatio(R.string.edit_crop_free, null),
    CropRatio(R.string.edit_crop_1_1, 1f),
    CropRatio(R.string.edit_crop_4_3, 4f / 3f),
    CropRatio(R.string.edit_crop_3_4, 3f / 4f),
    CropRatio(R.string.edit_crop_16_9, 16f / 9f),
    CropRatio(R.string.edit_crop_9_16, 9f / 16f),
)

/** 補正パネルの 1 スライダー（設計 §3.2 の 8 項目）。 */
private data class AdjustSpec(
    @StringRes val label: Int,
    val min: Float,
    val max: Float,
    val bipolar: Boolean,
    val get: (PhotoEditParams) -> Float,
    val set: (PhotoEditParams, Float) -> PhotoEditParams,
)

private val ADJUST_SPECS = listOf(
    AdjustSpec(R.string.edit_brightness, -1f, 1f, true, { it.brightness }, { p, v -> p.copy(brightness = v) }),
    AdjustSpec(R.string.edit_contrast, -1f, 1f, true, { it.contrast }, { p, v -> p.copy(contrast = v) }),
    AdjustSpec(R.string.edit_saturation, -1f, 1f, true, { it.saturation }, { p, v -> p.copy(saturation = v) }),
    AdjustSpec(R.string.edit_temperature, -1f, 1f, true, { it.temperature }, { p, v -> p.copy(temperature = v) }),
    AdjustSpec(R.string.edit_shadows, -1f, 1f, true, { it.shadows }, { p, v -> p.copy(shadows = v) }),
    AdjustSpec(R.string.edit_highlights, -1f, 1f, true, { it.highlights }, { p, v -> p.copy(highlights = v) }),
    AdjustSpec(R.string.edit_sharpness, 0f, 1f, false, { it.sharpness }, { p, v -> p.copy(sharpness = v) }),
    AdjustSpec(R.string.edit_denoise, 0f, 1f, false, { it.denoise }, { p, v -> p.copy(denoise = v) }),
)

/**
 * 写真編集画面（設計 §3.2）。
 *
 * - プレビューは AGSL `RenderEffect`（[PhotoShader]）で 60fps 反映、幾何は [PhotoExporter.geometryMatrix] を共有
 * - 補正 / フィルタ / 回転 / 切抜 の 4 タブ、Undo 20 手、`比較` 長押しで元画像、`保存` で非破壊書出
 * - 変更ありで戻る時は破棄確認
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PhotoEditScreen(fileName: String, onExit: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = LocalSnackbarHostState.current
    // MediaLibrary.dir() は mkdirs するため Main スレッドで呼ばない（P2-13）。
    // 実在確認は LaunchedEffect の IO 側で行う。
    val file = remember(fileName) { File(File(context.filesDir, "media"), fileName) }
    val history = remember(fileName) { EditHistory() }

    var params by remember(fileName) { mutableStateOf(PhotoEditParams.DEFAULT) }
    var toolIndex by rememberSaveable { mutableIntStateOf(0) }
    var ratioIndex by rememberSaveable { mutableIntStateOf(0) }
    var preview by remember(fileName) { mutableStateOf<Bitmap?>(null) }
    var loadFailed by remember(fileName) { mutableStateOf(false) }
    var exporting by remember { mutableStateOf(false) }
    var enhancing by remember { mutableStateOf(false) }
    var comparing by remember { mutableStateOf(false) }
    var discardDialog by remember { mutableStateOf(false) }
    // EditHistory.canUndo は Compose の State ではないため、明示的に再コンポーズを起こす（P1-34-1）
    var canUndo by remember(fileName) { mutableStateOf(false) }

    fun commitParams(next: PhotoEditParams) {
        params = history.commit(next)
        canUndo = history.canUndo
    }

    val tool = EditTool.entries[toolIndex.coerceIn(0, EditTool.entries.lastIndex)]
    val ratio = CROP_RATIOS[ratioIndex.coerceIn(0, CROP_RATIOS.lastIndex)].value
    val changed = params != PhotoEditParams.DEFAULT

    LaunchedEffect(file) {
        val decoded = withContext(Dispatchers.IO) { PhotoExporter.decode(file, PhotoExporter.PREVIEW_EDGE) }
        if (decoded == null) loadFailed = true else preview = decoded
    }

    fun notify(@StringRes message: Int) {
        scope.launch { snackbar.showSnackbar(context.getString(message)) }
    }

    LaunchedEffect(exporting) {
        if (exporting) comparing = false
    }

    val requestExit: () -> Unit = {
        if (!exporting) {
            if (changed) discardDialog = true else onExit()
        }
    }
    // 書出中は戻るを無効化して中断を防ぐ
    BackHandler(enabled = exporting || !discardDialog) {
        if (!exporting) requestExit()
    }

    val save: () -> Unit = {
        if (!exporting) {
            exporting = true
            scope.launch {
                val result = PhotoExporter.export(context, file, params)
                exporting = false
                // onExit で画面スコープが破棄されても通知が残るよう Toast で出す
                when (result) {
                    is PhotoExportResult.Success -> {
                        Toast.makeText(context.applicationContext, R.string.save_done, Toast.LENGTH_SHORT).show()
                        onExit()
                    }
                    PhotoExportResult.DecodeFailed ->
                        Toast.makeText(context.applicationContext, R.string.edit_corrupt_file, Toast.LENGTH_SHORT).show()
                    is PhotoExportResult.Failed ->
                        Toast.makeText(context.applicationContext, R.string.edit_save_failed, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    val autoEnhance: () -> Unit = {
        // 連打で解析ジョブが重ならないように 1 本だけ走らせる（P2-14）
        if (!exporting && !enhancing) {
            enhancing = true
            scope.launch {
                try {
                    val suggested = withContext(Dispatchers.Default) {
                        val analyzed = PhotoExporter.decode(file, PhotoExporter.ANALYZE_EDGE)
                            ?: return@withContext null
                        try {
                            val w = analyzed.width
                            val h = analyzed.height
                            val pixels = IntArray(w * h)
                            analyzed.getPixels(pixels, 0, w, 0, 0, w, h)
                            AutoEnhance.suggest(PhotoAnalyzer.analyze(pixels, w, h))
                        } finally {
                            analyzed.recycle()
                        }
                    }
                    if (suggested == null) {
                        notify(R.string.edit_corrupt_file)
                    } else {
                        // 幾何・フィルタはユーザー操作を尊重し、色調だけ差し替える
                        commitParams(
                            suggested.copy(
                                filter = params.filter,
                                filterStrength = params.filterStrength,
                                rotate90 = params.rotate90,
                                flipH = params.flipH,
                                levelDegrees = params.levelDegrees,
                                crop = params.crop,
                            ),
                        )
                    }
                } finally {
                    enhancing = false
                }
            }
        }
    }

    val frameAspect = preview?.let {
        val frame = PhotoEditGeometry.rotatedSize(it.width, it.height, params.rotate90)
        frame.width.toFloat() / frame.height.toFloat()
    } ?: 1f

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.edit)) },
                navigationIcon = {
                    IconButton(onClick = requestExit, enabled = !exporting) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.common_back),
                        )
                    }
                },
                actions = {
                    IconButton(
                        onClick = {
                            params = history.undo()
                            canUndo = history.canUndo
                        },
                        enabled = canUndo && !exporting,
                    ) {
                        Icon(
                            Icons.AutoMirrored.Outlined.Undo,
                            contentDescription = stringResource(R.string.edit_undo),
                        )
                    }
                    HoldIcon(
                        icon = Icons.Outlined.Compare,
                        label = stringResource(R.string.edit_compare),
                        enabled = !exporting,
                        onHoldChange = { comparing = it },
                    )
                    TextButton(onClick = save, enabled = !exporting && preview != null) {
                        Text(stringResource(R.string.edit_save))
                    }
                },
            )
        },
        bottomBar = {
            NavigationBar {
                EditTool.entries.forEach { entry ->
                    NavigationBarItem(
                        selected = tool == entry,
                        onClick = { toolIndex = entry.ordinal },
                        enabled = !exporting,
                        icon = { Icon(entry.icon, contentDescription = null) },
                        label = { Text(stringResource(entry.label)) },
                    )
                }
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainerLowest),
                contentAlignment = Alignment.Center,
            ) {
                val bitmap = preview
                if (bitmap == null) {
                    if (loadFailed) {
                        Text(
                            stringResource(R.string.edit_corrupt_file),
                            color = MaterialTheme.colorScheme.error,
                        )
                    } else {
                        CircularProgressIndicator()
                    }
                } else {
                    PreviewArea(
                        bitmap = bitmap,
                        params = params,
                        showOriginal = comparing,
                        cropEditing = tool == EditTool.CROP,
                        showGrid = tool == EditTool.ROTATE,
                        ratio = ratio,
                        onCropChange = { params = params.copy(crop = it) },
                        onCropCommit = { commitParams(params) },
                        onCompareChange = { comparing = it },
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(Spacing.lg),
                    )
                    if (comparing) {
                        Text(
                            stringResource(R.string.edit_original),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .padding(Spacing.lg)
                                .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.85f), RoundedCornerShape(Spacing.sm))
                                .padding(horizontal = Spacing.sm, vertical = Spacing.xs),
                        )
                    }
                }
                if (exporting) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color.Black.copy(alpha = 0.35f))
                            // 書出中は背後の操作を通さない（P2-14: タップ透過の防止）
                            .pointerInput(Unit) { detectTapGestures { } },
                        contentAlignment = Alignment.Center,
                    ) { CircularProgressIndicator() }
                }
            }
            HorizontalDivider()
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 148.dp),
            ) {
                when (tool) {
                    EditTool.ADJUST -> AdjustPanel(
                        params = params,
                        autoBusy = enhancing,
                        onChange = { params = it },
                        onCommit = { commitParams(params) },
                        onAuto = autoEnhance,
                        onReset = { commitParams(PhotoEditParams.DEFAULT) },
                    )
                    EditTool.FILTER -> FilterPanel(
                        params = params,
                        bitmap = preview,
                        onChange = { params = it },
                        onCommit = { commitParams(params) },
                    )
                    EditTool.ROTATE -> RotatePanel(
                        params = params,
                        onChange = { params = it },
                        onCommit = { commitParams(params) },
                    )
                    EditTool.CROP -> CropPanel(
                        ratioIndex = ratioIndex,
                        onRatio = { index ->
                            ratioIndex = index
                            val selected = CROP_RATIOS[index].value
                            if (selected != null) {
                                val bitmap = preview
                                val aspect = if (bitmap == null) {
                                    frameAspect
                                } else {
                                    val frame = PhotoEditGeometry.rotatedSize(bitmap.width, bitmap.height, params.rotate90)
                                    frame.width.toFloat() / frame.height.toFloat()
                                }
                                commitParams(
                                    params.copy(crop = PhotoEditGeometry.centeredCrop(selected, aspect)),
                                )
                            }
                        },
                        onResetFrame = { commitParams(params.copy(crop = CropRect())) },
                    )
                }
            }
        }
    }

    if (discardDialog) {
        AlertDialog(
            onDismissRequest = { discardDialog = false },
            title = { Text(stringResource(R.string.edit_discard)) },
            text = { Text(stringResource(R.string.edit_discard_message)) },
            confirmButton = {
                TextButton(onClick = {
                    discardDialog = false
                    onExit()
                }) { Text(stringResource(R.string.edit_discard)) }
            },
            dismissButton = {
                TextButton(onClick = { discardDialog = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

// ------------------------------------------------------------------------ プレビュー

/**
 * プレビュー領域。幾何は [PhotoExporter.geometryMatrix] を共有し、色調は [PhotoShader] の
 * `RenderEffect` を graphicsLayer に載せる（設計 §3.2）。切抜中は切抜前フレーム全体を表示し、
 * 枠だけを [CropOverlay] で動かす。
 */
@Composable
private fun PreviewArea(
    bitmap: Bitmap,
    params: PhotoEditParams,
    showOriginal: Boolean,
    cropEditing: Boolean,
    showGrid: Boolean,
    ratio: Float?,
    onCropChange: (CropRect) -> Unit,
    onCropCommit: () -> Unit,
    onCompareChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    BoxWithConstraints(modifier = modifier, contentAlignment = Alignment.Center) {
        val geometryParams = if (cropEditing) params.copy(crop = CropRect()) else params
        val out = PhotoEditGeometry.outputSize(bitmap.width, bitmap.height, params.rotate90, geometryParams.crop)
        val scale = min(maxWidth.value / out.width, maxHeight.value / out.height)
        val widthDp = (out.width * scale).dp
        val heightDp = (out.height * scale).dp

        // 幾何パラメータ（切抜・回転・水平）を含めないキーでシェーダを再利用する（P1-34-4）。
        // これらは Canvas 側の Matrix / 表示サイズが担うため、切抜ドラッグ中に再コンパイルしない。
        val toneKey = remember(params) {
            params.copy(rotate90 = 0, flipH = false, levelDegrees = 0f, crop = CropRect())
        }
        val effect = remember(toneKey, showOriginal, widthDp, heightDp) {
            val px = with(density) { widthDp.toPx() }
            val py = with(density) { heightDp.toPx() }
            if (showOriginal || px < 1f || py < 1f) {
                null
            } else {
                PhotoShader.createRenderEffect(toneKey, px, py)
            }
        }
        val matrix = remember(bitmap, geometryParams) {
            PhotoExporter.geometryMatrix(bitmap.width, bitmap.height, geometryParams)
        }
        val paint = remember { AndroidPaint(AndroidPaint.FILTER_BITMAP_FLAG or AndroidPaint.DITHER_FLAG) }
        val frame = PhotoEditGeometry.rotatedSize(bitmap.width, bitmap.height, params.rotate90)

        val currentCompare by rememberUpdatedState(onCompareChange)
        val holdToCompare = if (cropEditing) {
            Modifier
        } else {
            Modifier.pointerInput(Unit) {
                detectTapGestures(
                    onPress = {
                        currentCompare(true)
                        // キャンセルでも必ず解除する（固着防止）
                        try {
                            tryAwaitRelease()
                        } finally {
                            currentCompare(false)
                        }
                    },
                )
            }
        }
        Box(
            modifier = Modifier
                .size(widthDp, heightDp)
                .then(holdToCompare),
        ) {
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .clipToBounds()
                    .graphicsLayer { renderEffect = effect?.asComposeRenderEffect() },
            ) {
                val k = size.width / out.width.toFloat()
                drawIntoCanvas { canvas ->
                    val native = canvas.nativeCanvas
                    val saved = native.save()
                    native.scale(k, k)
                    if (showOriginal) {
                        native.drawBitmap(
                            bitmap,
                            null,
                            fitRect(out.width.toFloat(), out.height.toFloat(), bitmap.width.toFloat() / bitmap.height),
                            paint,
                        )
                    } else {
                        native.drawBitmap(bitmap, matrix, paint)
                    }
                    native.restoreToCount(saved)
                }
            }
            if (showGrid && !showOriginal) {
                // 水平調整中のガイド（設計 §3.2）
                Canvas(Modifier.fillMaxSize()) {
                    val color = Color.White.copy(alpha = 0.35f)
                    val line = 1.dp.toPx()
                    for (i in 1..2) {
                        val x = size.width * i / 3f
                        drawLine(color, Offset(x, 0f), Offset(x, size.height), line)
                        val y = size.height * i / 3f
                        drawLine(color, Offset(0f, y), Offset(size.width, y), line)
                    }
                }
            }
            if (cropEditing) {
                CropOverlay(
                    crop = params.crop,
                    onCropChange = onCropChange,
                    ratio = ratio,
                    imageAspect = frame.width.toFloat() / frame.height.toFloat(),
                    onCropCommit = onCropCommit,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

/** [aspect]（幅/高さ）の矩形を幅 [width] × 高さ [height] へ内接させる（はみ出さない）。 */
private fun fitRect(width: Float, height: Float, aspect: Float): RectF {
    if (aspect <= 0f || width <= 0f || height <= 0f) return RectF(0f, 0f, width, height)
    val frameAspect = width / height
    return if (aspect >= frameAspect) {
        // 画像の方が横長: 幅いっぱい、高さ = 幅 / aspect
        val h = width / aspect
        RectF(0f, (height - h) / 2f, width, (height + h) / 2f)
    } else {
        // 画像の方が縦長: 高さいっぱい、幅 = 高さ × aspect
        val w = height * aspect
        RectF((width - w) / 2f, 0f, (width + w) / 2f, height)
    }
}

// ----------------------------------------------------------------------- 操作パネル

@Composable
private fun AdjustPanel(
    params: PhotoEditParams,
    autoBusy: Boolean,
    onChange: (PhotoEditParams) -> Unit,
    onCommit: () -> Unit,
    onAuto: () -> Unit,
    onReset: () -> Unit,
) {
    var specIndex by rememberSaveable { mutableIntStateOf(0) }
    val spec = ADJUST_SPECS[specIndex.coerceIn(0, ADJUST_SPECS.lastIndex)]
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.lg, vertical = Spacing.sm),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
            FilledTonalButton(onClick = onAuto, enabled = !autoBusy) {
                Text(stringResource(R.string.edit_auto))
            }
            TextButton(onClick = onReset) { Text(stringResource(R.string.edit_reset)) }
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            items(ADJUST_SPECS) { entry ->
                FilterChip(
                    selected = entry == spec,
                    onClick = { specIndex = ADJUST_SPECS.indexOf(entry) },
                    label = { Text(stringResource(entry.label)) },
                )
            }
        }
        Spacer(Modifier.height(Spacing.xs))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Slider(
                value = spec.get(params).coerceIn(spec.min, spec.max),
                onValueChange = { onChange(spec.set(params, it)) },
                valueRange = spec.min..spec.max,
                onValueChangeFinished = onCommit,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.size(Spacing.sm))
            Text(
                text = formatValue(spec.get(params), spec.bipolar),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.width(44.dp),
            )
        }
    }
}

@Composable
private fun FilterPanel(
    params: PhotoEditParams,
    bitmap: Bitmap?,
    onChange: (PhotoEditParams) -> Unit,
    onCommit: () -> Unit,
) {
    val density = LocalDensity.current
    val thumbPx = with(density) { 64.dp.toPx() }
    // pointerInput(Unit) は初回のクロージャを保持してしまうため、最新の params を参照する（P1-34-2）
    val currentParams by rememberUpdatedState(params)
    val currentOnChange by rememberUpdatedState(onChange)
    val currentOnCommit by rememberUpdatedState(onCommit)
    val thumbImage = remember(bitmap) { bitmap?.asImageBitmap() }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.lg, vertical = Spacing.sm),
    ) {
        LazyRow(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            items(FilterPreset.entries) { preset ->
                val selected = params.filter == preset
                val thumbParams = remember(preset) {
                    PhotoEditParams(filter = preset, filterStrength = 0.8f)
                }
                val effect = remember(bitmap, preset, thumbPx) {
                    if (bitmap == null) {
                        null
                    } else {
                        PhotoShader.createRenderEffect(thumbParams, thumbPx, thumbPx)
                    }
                }
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable {
                            currentOnChange(currentParams.copy(filter = preset))
                            currentOnCommit()
                        }
                        .padding(Spacing.xs),
                ) {
                    Box(
                        modifier = Modifier
                            .size(64.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .border(
                                width = if (selected) Spacing.stroke else 1.dp,
                                color = if (selected) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.outlineVariant
                                },
                                shape = RoundedCornerShape(8.dp),
                            ),
                    ) {
                        if (thumbImage != null) {
                            Image(
                                bitmap = thumbImage,
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .graphicsLayer { renderEffect = effect?.asComposeRenderEffect() },
                            )
                        }
                    }
                    Text(
                        text = stringResource(filterLabel(preset)),
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                    )
                }
            }
        }
        Spacer(Modifier.height(Spacing.xs))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.edit_strength), style = MaterialTheme.typography.labelMedium)
            Slider(
                value = params.filterStrength.coerceIn(0f, 1f),
                onValueChange = { onChange(params.copy(filterStrength = it)) },
                valueRange = 0f..1f,
                onValueChangeFinished = onCommit,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = formatValue(params.filterStrength, bipolar = false),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.width(44.dp),
            )
        }
    }
}

@Composable
private fun RotatePanel(
    params: PhotoEditParams,
    onChange: (PhotoEditParams) -> Unit,
    onCommit: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.lg, vertical = Spacing.sm),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            OutlinedButton(onClick = {
                onChange(params.copy(rotate90 = PhotoEditGeometry.rotateLeft(params.rotate90)))
                onCommit()
            }) { Text(stringResource(R.string.edit_rotate_left)) }
            OutlinedButton(onClick = {
                onChange(params.copy(rotate90 = PhotoEditGeometry.rotateRight(params.rotate90)))
                onCommit()
            }) { Text(stringResource(R.string.edit_rotate_right)) }
            OutlinedButton(onClick = {
                onChange(params.copy(flipH = !params.flipH))
                onCommit()
            }) { Text(stringResource(R.string.edit_flip_h)) }
        }
        Spacer(Modifier.height(Spacing.xs))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.edit_level), style = MaterialTheme.typography.labelMedium)
            Slider(
                value = params.levelDegrees.coerceIn(-45f, 45f),
                onValueChange = { raw ->
                    // 0° 付近 ±0.8° はスナップ（設計 §3.2）
                    val snapped = if (raw > -0.8f && raw < 0.8f) 0f else raw
                    onChange(params.copy(levelDegrees = snapped))
                },
                valueRange = -45f..45f,
                onValueChangeFinished = onCommit,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = String.format(Locale.US, "%+.1f°", params.levelDegrees),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.width(56.dp),
            )
        }
    }
}

@Composable
private fun CropPanel(
    ratioIndex: Int,
    onRatio: (Int) -> Unit,
    onResetFrame: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.lg, vertical = Spacing.sm),
    ) {
        LazyRow(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            items(CROP_RATIOS) { entry ->
                FilterChip(
                    selected = CROP_RATIOS.indexOf(entry) == ratioIndex,
                    onClick = { onRatio(CROP_RATIOS.indexOf(entry)) },
                    label = { Text(stringResource(entry.label)) },
                )
            }
        }
        Spacer(Modifier.height(Spacing.sm))
        TextButton(onClick = onResetFrame) { Text(stringResource(R.string.edit_reset)) }
    }
}

// -------------------------------------------------------------------------- helpers

/** 押している間だけ有効なアイコンボタン（`比較`）。 */
@Composable
private fun HoldIcon(
    icon: ImageVector,
    label: String,
    enabled: Boolean = true,
    onHoldChange: (Boolean) -> Unit,
) {
    IconButton(
        onClick = {},
        enabled = enabled,
        modifier = if (enabled) {
            Modifier.pointerInput(label) {
                detectTapGestures(
                    onPress = {
                        onHoldChange(true)
                        // キャンセル時も必ず解除する（比較表示の固着防止）
                        try {
                            tryAwaitRelease()
                        } finally {
                            onHoldChange(false)
                        }
                    },
                )
            }
        } else {
            Modifier
        },
    ) {
        Icon(icon, contentDescription = label)
    }
}

@StringRes
private fun filterLabel(preset: FilterPreset): Int = when (preset) {
    FilterPreset.NONE -> R.string.edit_filter_none
    FilterPreset.VIVID -> R.string.edit_filter_vivid
    FilterPreset.NATURAL -> R.string.edit_filter_natural
    FilterPreset.WARM -> R.string.edit_filter_warm
    FilterPreset.COOL -> R.string.edit_filter_cool
    FilterPreset.CINEMA -> R.string.edit_filter_cinema
    FilterPreset.MONO -> R.string.edit_filter_mono
    FilterPreset.HIGH_CONTRAST -> R.string.edit_filter_high_contrast
}

/** スライダ数値表示。双極系は符号付き、単極系は 0..100。 */
private fun formatValue(value: Float, bipolar: Boolean): String {
    val scaled = (value * 100f).roundToInt()
    return if (bipolar && scaled > 0) "+$scaled" else "$scaled"
}
