package dev.dpvr.g5.ui.edit

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import dev.dpvr.g5.edit.CropCorner
import dev.dpvr.g5.edit.CropRect
import dev.dpvr.g5.edit.PhotoEditGeometry
import dev.dpvr.g5.ui.theme.Spacing

/**
 * 切抜モードの枠（設計 §3.2）: 3×3 グリッド・4 隅ドラッグ・外側スクリム・比率固定。
 *
 * 呼び出し側は **切抜前フレーム（回転＋水平補正済みの全体）をちょうど覆う大きさ** で置くこと。
 * 座標は 0..1 の正規化なので、表示倍率が変わっても枠は画像に追従する。
 *
 * [onCropCommit] はドラッグ終了時に 1 回だけ呼ぶ（Undo 履歴へ積むため）。ドラッグ中の
 * [onCropChange] は履歴に入れない。
 */
@Composable
fun CropOverlay(
    crop: CropRect,
    onCropChange: (CropRect) -> Unit,
    ratio: Float?,
    imageAspect: Float,
    modifier: Modifier = Modifier,
    onCropCommit: () -> Unit = {},
) {
    val clamped = PhotoEditGeometry.clampCrop(crop)
    var corner by remember { mutableStateOf<CropCorner?>(null) }
    var dragged by remember { mutableStateOf(false) }
    // pointerInput を再起動せずに最新値を使う（再起動するとドラッグが中断される）
    val currentCrop by rememberUpdatedState(clamped)
    val currentRatio by rememberUpdatedState(ratio)
    val currentAspect by rememberUpdatedState(imageAspect)
    val currentChange by rememberUpdatedState(onCropChange)
    val currentCommit by rememberUpdatedState(onCropCommit)

    Canvas(
        modifier = modifier.pointerInput(Unit) {
            detectDragGestures(
                onDragStart = { offset ->
                    // 0 除算・負サイズの保護（レイアウト前のイベントでも落ちない）
                    if (size.width <= 0 || size.height <= 0) {
                        corner = null
                        return@detectDragGestures
                    }
                    dragged = false
                    corner = PhotoEditGeometry.nearestCorner(
                        crop = currentCrop,
                        nx = offset.x / size.width,
                        ny = offset.y / size.height,
                    )
                },
                onDragEnd = {
                    corner = null
                    if (dragged) currentCommit()
                    dragged = false
                },
                onDragCancel = {
                    corner = null
                    if (dragged) currentCommit()
                    dragged = false
                },
                onDrag = { change, dragAmount ->
                    val target = corner ?: return@detectDragGestures
                    if (size.width <= 0 || size.height <= 0) return@detectDragGestures
                    change.consume()
                    dragged = true
                    currentChange(
                        PhotoEditGeometry.resizeCrop(
                            crop = currentCrop,
                            corner = target,
                            dx = dragAmount.x / size.width,
                            dy = dragAmount.y / size.height,
                            ratio = currentRatio,
                            imageAspect = currentAspect,
                        ),
                    )
                },
            )
        },
    ) {
        val rect = Rect(
            left = clamped.left * size.width,
            top = clamped.top * size.height,
            right = clamped.right * size.width,
            bottom = clamped.bottom * size.height,
        )
        val scrim = Color.Black.copy(alpha = 0.55f)
        // 枠の外側を暗くする
        drawRect(scrim, topLeft = Offset.Zero, size = Size(size.width, rect.top))
        drawRect(scrim, topLeft = Offset(0f, rect.bottom), size = Size(size.width, size.height - rect.bottom))
        drawRect(scrim, topLeft = Offset(0f, rect.top), size = Size(rect.left, rect.height))
        drawRect(scrim, topLeft = Offset(rect.right, rect.top), size = Size(size.width - rect.right, rect.height))

        // 3×3 ガイド
        val gridColor = Color.White.copy(alpha = 0.55f)
        val thin = 1.dp.toPx()
        for (i in 1..2) {
            val x = rect.left + rect.width * i / 3f
            drawLine(gridColor, Offset(x, rect.top), Offset(x, rect.bottom), thin)
            val y = rect.top + rect.height * i / 3f
            drawLine(gridColor, Offset(rect.left, y), Offset(rect.right, y), thin)
        }

        drawRect(
            color = Color.White,
            topLeft = Offset(rect.left, rect.top),
            size = Size(rect.width, rect.height),
            style = Stroke(width = Spacing.stroke.toPx()),
        )

        // 4 隅のドラッグハンドル
        val handle = 7.dp.toPx()
        listOf(rect.topLeft, rect.topRight, rect.bottomLeft, rect.bottomRight).forEach {
            drawCircle(Color.White, radius = handle, center = it)
            drawCircle(Color.Black.copy(alpha = 0.35f), radius = handle, center = it, style = Stroke(1.dp.toPx()))
        }
    }
}
