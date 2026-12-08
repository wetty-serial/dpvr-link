package dev.dpvr.g5.ui

import android.content.Context
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import coil3.ImageLoader
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.video.VideoFrameDecoder
import dev.dpvr.g5.ui.theme.Spacing
import io.github.wettyserial.g5.wifi.GlassFile
import dev.dpvr.g5.wifi.LocalMedia

/**
 * アプリで 1 個だけの [ImageLoader]（動画のフレームもサムネイルに使う）。
 * 画面ごとに作ると同じディスクキャッシュを複数インスタンスが同時に触って壊れる。
 */
object MediaImageLoader {
    @Volatile
    private var instance: ImageLoader? = null

    fun get(context: Context): ImageLoader = instance ?: synchronized(this) {
        instance ?: ImageLoader.Builder(context.applicationContext)
            .components { add(VideoFrameDecoder.Factory()) }
            .build()
            .also { instance = it }
    }
}

/** アプリ共通の ImageLoader を返す（Composable からはこれを呼ぶ）。 */
@Composable
fun rememberMediaImageLoader(): ImageLoader {
    val context = LocalContext.current.applicationContext
    return remember(context) { MediaImageLoader.get(context) }
}

/** 写真・動画は Coil、音声はアイコン＋ファイル名。 */
@Composable
fun MediaThumbnail(
    media: LocalMedia,
    loader: ImageLoader,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    contentDescription: String? = media.file.name,
) {
    if (media.kind == GlassFile.Kind.AUDIO) {
        Column(
            modifier = modifier
                .clip(MaterialTheme.shapes.small)
                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                .padding(Spacing.sm),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                Icons.Filled.AudioFile,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(Spacing.xs))
            Text(
                media.file.name,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    } else {
        val context = LocalContext.current
        // 同じ名前で中身が変わる（グラス再起動で IMAG0001 が振り直し・手振れ補正で置き換え）ので、
        // キャッシュキーに更新時刻とサイズを入れる。パスだけだと古いサムネが出続けた（実機 2026-12-08）
        val file = media.file
        val version = "${file.absolutePath}:${media.modified}:${media.size}"
        val request = remember(version) {
            ImageRequest.Builder(context)
                .data(Uri.fromFile(file))
                .memoryCacheKey(version)
                .diskCacheKey(version)
                .build()
        }
        AsyncImage(
            model = request,
            contentDescription = contentDescription,
            imageLoader = loader,
            modifier = modifier.fillMaxSize(),
            contentScale = contentScale,
        )
    }
}
