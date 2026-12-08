package dev.dpvr.g5.stream

import android.content.Context
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import io.github.wettyserial.g5.ble.G5BleTransport
import dev.dpvr.g5.core.SettingsRepository
import dev.dpvr.g5.wifi.MediaExport
import java.io.File
import java.util.concurrent.Executors

/**
 * ライブ録画の後処理: 手振れ補正（vid.stab の 2 パス）＋ノイズ除去（hqdn3d）＋軽いシャープ。
 * 録画を閉じたあと 1 本ずつ順に処理し、成功したら元のファイルを置き換える（失敗時は元のまま）。
 * 終わったら保存先フォルダへ複製する。設定 [dev.dpvr.g5.core.Settings.liveStabilize] が OFF なら複製だけ。
 *
 * 補正の強さは実録画に掛けて見比べた値。
 * optzoom=0・zoom=8 で端を 8% 切り、黒縁を出さない。
 */
object LiveStabilizer {
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "g5-stab").apply { isDaemon = true } }

    private fun log(s: String) = G5BleTransport.log("STAB $s")

    fun processAsync(ctx: Context, file: File) {
        val c = ctx.applicationContext
        io.execute {
            runCatching {
                val st = SettingsRepository.get(c).settings.value
                // 鮮明化つきの録画は既にシャープ済みなので、重ねて掛けない
                if (st.liveStabilize) stabilize(c, file, sharpen = !st.liveEnhance)
            }.onFailure { log("ERR ${it.javaClass.simpleName}: ${it.message}") }
            MediaExport.copyAsync(c, file)
        }
    }

    private fun stabilize(c: Context, file: File, sharpen: Boolean) {
        if (!file.isFile) return
        val t0 = System.currentTimeMillis()
        val trf = File(c.cacheDir, "${file.nameWithoutExtension}.trf")
        // 一覧に出さないよう「.」始まりの一時名に書き、成功してから置き換える
        val tmp = File(file.parentFile, ".${file.nameWithoutExtension}.stab.mp4")
        try {
            val detect = FFmpegKit.executeWithArguments(
                arrayOf(
                    "-y", "-i", file.absolutePath,
                    "-vf", "vidstabdetect=shakiness=8:accuracy=15:result=${trf.absolutePath}",
                    "-f", "null", "-",
                ),
            )
            if (!ReturnCode.isSuccess(detect.returnCode)) {
                log("detect failed ${file.name} rc=${detect.returnCode} ${detect.failStackTrace ?: ""}")
                return
            }
            val transform = FFmpegKit.executeWithArguments(
                arrayOf(
                    "-y", "-i", file.absolutePath,
                    "-vf", "vidstabtransform=input=${trf.absolutePath}:smoothing=15:optzoom=0:zoom=8,hqdn3d=2:2:6:6" +
                        if (sharpen) ",unsharp=5:5:0.6" else "",
                    "-c:v", "libx264", "-preset", "veryfast", "-crf", "21", "-pix_fmt", "yuv420p",
                    "-c:a", "copy", "-movflags", "+faststart",
                    tmp.absolutePath,
                ),
            )
            if (!ReturnCode.isSuccess(transform.returnCode) || tmp.length() <= 0) {
                log("transform failed ${file.name} rc=${transform.returnCode}")
                return
            }
            val modified = file.lastModified()
            if (!tmp.renameTo(file)) { log("rename failed ${file.name}"); return }
            file.setLastModified(modified)
            log("done ${file.name} bytes=${file.length()} ms=${System.currentTimeMillis() - t0}")
        } finally {
            trf.delete()
            tmp.delete()
        }
    }
}
