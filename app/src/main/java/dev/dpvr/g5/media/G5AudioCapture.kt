package dev.dpvr.g5.media

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import io.github.wettyserial.g5.G5Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * グラスのマイクを HFP/SCO で実時間に取る。PCM 16kHz モノラル 16bit。
 * record() は検証用に WAV へ書き、captureVadAsync() は AI 音声入力用に発話検出〜無音 1.2 秒 / 最大 30 秒で WAV を返す。
 * SCO 端末が無ければ端末内蔵マイクへフォールバックする。
 *
 * 両方とも **スレッド本体を try/finally で囲み**、AudioRecord / ファイル / SCO / AudioManager.mode を
 * 必ず戻す。`running` は [AtomicBoolean]（録音・VAD の同時開始と、異常終了後の「MIC busy」永久化を防ぐ）。
 */
object G5AudioCapture {
    const val RATE = 16000

    private val running = AtomicBoolean(false)

    private fun scoDevice(am: AudioManager?): AudioDeviceInfo? =
        am?.availableCommunicationDevices?.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }

    /** SCO リンクを張って入力デバイスを返す（失敗・キャンセル時は null）。 */
    private fun acquireScoInput(am: AudioManager?, dev: AudioDeviceInfo, label: String): AudioDeviceInfo? {
        val ok = runCatching { am?.setCommunicationDevice(dev) == true }.getOrDefault(false)
        if (ok && am != null) runCatching { am.mode = AudioManager.MODE_IN_COMMUNICATION }
        var waited = 0
        while (ok && running.get() && waited < SCO_WAIT_MS &&
            (am?.communicationDevice?.type ?: AudioDeviceInfo.TYPE_UNKNOWN) != AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        ) {
            Thread.sleep(100)
            waited += 100
        }
        val scoIn = am?.getDevices(AudioManager.GET_DEVICES_INPUTS)
            ?.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
        G5Log.i("$label sco=${dev.productName} set=$ok comm=${am?.communicationDevice?.type} waited=${waited}ms in=${scoIn?.productName}")
        return scoIn
    }

    private fun releaseAudio(rec: AudioRecord?, am: AudioManager?, previousMode: Int) {
        runCatching { if (rec?.recordingState == AudioRecord.RECORDSTATE_RECORDING) rec.stop() }
        runCatching { rec?.release() }
        runCatching { am?.clearCommunicationDevice() }
        runCatching { am?.mode = previousMode }
        running.set(false)
    }

    /** seconds 秒録って files/mic-*.wav に保存。RMS をログに出す */
    fun record(ctx: Context, seconds: Int) {
        if (!running.compareAndSet(false, true)) {
            G5Log.i("MIC busy")
            return
        }
        thread(name = "g5-mic") {
            val am = ctx.getSystemService(AudioManager::class.java)
            var rec: AudioRecord? = null
            var raf: RandomAccessFile? = null
            val previousMode = runCatching { am.mode }.getOrDefault(AudioManager.MODE_NORMAL)
            try {
                val dev = scoDevice(am)
                if (dev == null) {
                    G5Log.i("MIC no SCO device")
                    return@thread
                }
                val scoIn = acquireScoInput(am, dev, "MIC")

                val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                if (minBuf <= 0) {
                    G5Log.i("MIC bad min buffer $minBuf")
                    return@thread
                }
                val created = runCatching {
                    AudioRecord(
                        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                        RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        maxOf(minBuf, RATE),
                    )
                }.onFailure { G5Log.i("MIC no permission ${it.javaClass.simpleName}") }.getOrNull()
                    ?: return@thread
                rec = created
                if (created.state != AudioRecord.STATE_INITIALIZED) {
                    G5Log.i("MIC init failed state=${created.state}")
                    return@thread
                }
                runCatching { created.setPreferredDevice(scoIn) }
                Thread.sleep(800)
                val out = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "mic-${System.currentTimeMillis()}.wav")
                val f = RandomAccessFile(out, "rw")
                raf = f
                f.setLength(0)
                f.write(ByteArray(Wav.HEADER_BYTES))
                val buf = ShortArray(RATE / 50) // 20ms
                var total = 0L
                var sumSq = 0.0
                var peak = 0
                created.startRecording()
                G5Log.i("MIC start state=${created.recordingState} routed=${created.routedDevice?.productName}")
                val end = System.currentTimeMillis() + seconds * 1000L
                while (running.get() && System.currentTimeMillis() < end) {
                    val n = try {
                        created.read(buf, 0, buf.size)
                    } catch (e: Exception) {
                        G5Log.i("MIC read ERR ${e.javaClass.simpleName}")
                        break
                    }
                    if (n < 0) {
                        // BT SCO 切断（ERROR_DEAD_OBJECT 等）で無限に回り続けないよう抜ける
                        G5Log.i("MIC read $n: stop")
                        break
                    }
                    if (n == 0) continue
                    var sum = 0.0
                    for (i in 0 until n) {
                        val s = buf[i].toInt()
                        sum += s.toDouble() * s
                        val a = abs(s)
                        if (a > peak) peak = a
                    }
                    sumSq += sum
                    f.write(buf.toPcm16(n))
                    total += n
                }
                runCatching {
                    f.seek(0)
                    f.write(Wav.header((total * 2).toInt(), RATE, 1))
                }
                val rms = if (total > 0) sqrt(sumSq / total) else 0.0
                G5Log.i("MIC done samples=$total rms=${"%.1f".format(rms)} peak=$peak file=${out.absolutePath}")
            } catch (e: Exception) {
                G5Log.i("MIC error ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                runCatching { raf?.close() }
                releaseAudio(rec, am, previousMode)
            }
        }
    }

    /**
     * VAD 収録の開始。発話検出までは捨て、発話後の無音 1.2 秒・最大 30 秒・[stop] のいずれかで WAV を返す。
     * SCO 端末が繋がっていればグラスのマイク、無ければ端末内蔵マイクを使う。
     */
    fun captureVadAsync(ctx: Context, onResult: (ByteArray?) -> Unit) {
        if (!running.compareAndSet(false, true)) {
            G5Log.i("MIC busy")
            onResult(null)
            return
        }
        thread(name = "g5-mic-vad") {
            val am = ctx.getSystemService(AudioManager::class.java)
            var rec: AudioRecord? = null
            var wav: ByteArray? = null
            val previousMode = runCatching { am.mode }.getOrDefault(AudioManager.MODE_NORMAL)
            try {
                val sco = scoDevice(am)
                val scoIn = if (sco != null) {
                    acquireScoInput(am, sco, "MIC vad")
                } else {
                    G5Log.i("MIC vad no SCO device: fallback to phone mic")
                    null
                }
                val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                if (minBuf <= 0) {
                    G5Log.i("MIC vad bad min buffer $minBuf")
                } else {
                    val source = if (scoIn != null) MediaRecorder.AudioSource.VOICE_COMMUNICATION else MediaRecorder.AudioSource.MIC
                    val created = AudioRecord(
                        source,
                        RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        maxOf(minBuf, RATE),
                    )
                    rec = created
                    if (created.state != AudioRecord.STATE_INITIALIZED) {
                        G5Log.i("MIC vad init failed state=${created.state}")
                    } else {
                        if (scoIn != null) {
                            runCatching { created.setPreferredDevice(scoIn) }
                            Thread.sleep(800)
                        }
                        val vad = EnergyVad()
                        val pcm = ByteArrayOutputStream()
                        val buf = ShortArray(RATE / 50) // 20ms
                        created.startRecording()
                        G5Log.i("MIC vad start routed=${created.routedDevice?.productName} state=${created.recordingState}")
                        while (running.get()) {
                            val n = try {
                                created.read(buf, 0, buf.size)
                            } catch (e: Exception) {
                                G5Log.i("MIC vad read ERR ${e.javaClass.simpleName}")
                                break
                            }
                            if (n < 0) {
                                // 負の戻りが続くと vad も時間も進まず CPU 100% の無限ループになる
                                G5Log.i("MIC vad read $n: stop")
                                break
                            }
                            if (n == 0) continue
                            val signal = vad.feed(buf, n)
                            if (vad.started) pcm.write(buf.toPcm16(n))
                            if (signal == EnergyVad.Signal.STOP) break
                        }
                        val data = pcm.toByteArray()
                        if (data.isNotEmpty()) wav = Wav.pcm16(data, RATE)
                        G5Log.i("MIC vad done samples=${data.size / 2} wav=${wav?.size ?: 0}")
                    }
                }
            } catch (e: SecurityException) {
                G5Log.i("MIC no permission")
            } catch (e: Exception) {
                G5Log.i("MIC vad error ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                releaseAudio(rec, am, previousMode)
                // 例外でも絶対に返す（返さないと AI 音声入力が永久ハングする）
                runCatching { onResult(wav) }
            }
        }
    }

    fun stop() {
        running.set(false)
    }

    private fun ShortArray.toPcm16(count: Int): ByteArray {
        val bytes = ByteArray(count * 2)
        for (i in 0 until count) {
            val v = this[i].toInt()
            bytes[i * 2] = v.toByte()
            bytes[i * 2 + 1] = (v shr 8).toByte()
        }
        return bytes
    }

    /** SCO リンクが張れるまでの待ち上限。 */
    private const val SCO_WAIT_MS = 3_000L
}
