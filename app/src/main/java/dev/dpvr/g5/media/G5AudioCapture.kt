package dev.dpvr.g5.media

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import io.github.wettyserial.g5.ble.G5BleTransport
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.sqrt

/**
 * グラスのマイクを HFP/SCO で実時間に取る。PCM 16kHz モノラル 16bit。
 * onPcm に 20ms ごとのチャンクを渡す（将来 Hermes へ流す口）。record() は検証用に WAV へも書く。
 * captureVadAsync() は AI 音声入力用: 発話で開始し、無音 1.2 秒 / 最大 30 秒 / stop() で終了して WAV を返す。
 * SCO 端末が無ければ端末内蔵マイクへフォールバックする。
 *
 * 両方とも **スレッド本体を try/finally で囲み**、AudioRecord / ファイル / SCO / AudioManager.mode を
 * 必ず戻す。`running` は [AtomicBoolean]（録音・VAD の同時開始と、異常終了後の「MIC busy」永久化を防ぐ）。
 */
object G5AudioCapture {
    const val RATE = 16000

    private val running = AtomicBoolean(false)
    var onPcm: ((ShortArray, Int) -> Unit)? = null

    val isCapturing: Boolean get() = running.get()

    private fun scoDevice(am: AudioManager?): AudioDeviceInfo? =
        am?.availableCommunicationDevices?.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }

    /** seconds 秒録って files/mic-*.wav に保存。RMS をログに出す */
    fun record(ctx: Context, seconds: Int) {
        if (!running.compareAndSet(false, true)) {
            G5BleTransport.log("MIC busy")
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
                    G5BleTransport.log("MIC no SCO device")
                    return@thread
                }
                val ok = runCatching { am?.setCommunicationDevice(dev) == true }.getOrDefault(false)
                if (ok && am != null) runCatching { am.mode = AudioManager.MODE_IN_COMMUNICATION }
                G5BleTransport.log("MIC sco=${dev.productName} set=$ok")
                // SCO リンクが張れるまで待つ（setCommunicationDevice 直後はまだ内蔵マイク）
                var waited = 0
                while (running.get() && waited < SCO_WAIT_MS &&
                    (am?.communicationDevice?.type ?: AudioDeviceInfo.TYPE_UNKNOWN) != AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                ) {
                    Thread.sleep(100)
                    waited += 100
                }
                val scoIn = am?.getDevices(AudioManager.GET_DEVICES_INPUTS)
                    ?.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                G5BleTransport.log("MIC comm=${am?.communicationDevice?.type} waited=${waited}ms in=${scoIn?.productName}")

                val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                if (minBuf <= 0) {
                    G5BleTransport.log("MIC bad min buffer $minBuf")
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
                }.onFailure { G5BleTransport.log("MIC no permission ${it.javaClass.simpleName}") }.getOrNull()
                    ?: return@thread
                rec = created
                if (created.state != AudioRecord.STATE_INITIALIZED) {
                    G5BleTransport.log("MIC init failed state=${created.state}")
                    return@thread
                }
                runCatching { created.setPreferredDevice(scoIn) }
                Thread.sleep(800)
                val out = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "mic-${System.currentTimeMillis()}.wav")
                val f = RandomAccessFile(out, "rw")
                raf = f
                f.setLength(0)
                f.write(ByteArray(44))
                val buf = ShortArray(RATE / 50) // 20ms
                var total = 0L
                var sumSq = 0.0
                var peak = 0
                created.startRecording()
                G5BleTransport.log("MIC start state=${created.recordingState} routed=${created.routedDevice?.productName}")
                val end = System.currentTimeMillis() + seconds * 1000L
                while (running.get() && System.currentTimeMillis() < end) {
                    val n = try {
                        created.read(buf, 0, buf.size)
                    } catch (e: Exception) {
                        G5BleTransport.log("MIC read ERR ${e.javaClass.simpleName}")
                        break
                    }
                    if (n < 0) {
                        // BT SCO 切断（ERROR_DEAD_OBJECT 等）で無限に回り続けないよう抜ける
                        G5BleTransport.log("MIC read $n: stop")
                        break
                    }
                    if (n == 0) continue
                    onPcm?.invoke(buf, n)
                    var sum = 0.0
                    for (i in 0 until n) {
                        val s = buf[i].toInt()
                        sum += s.toDouble() * s
                        if (kotlin.math.abs(s) > peak) peak = kotlin.math.abs(s)
                    }
                    sumSq += sum
                    f.write(buf.toPcm16(n))
                    total += n
                }
                runCatching { writeWavHeader(f, total) }
                val rms = if (total > 0) sqrt(sumSq / total) else 0.0
                G5BleTransport.log("MIC done samples=$total rms=${"%.1f".format(rms)} peak=$peak file=${out.absolutePath}")
            } catch (e: Exception) {
                G5BleTransport.log("MIC error ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                runCatching { if (rec?.recordingState == AudioRecord.RECORDSTATE_RECORDING) rec?.stop() }
                runCatching { rec?.release() }
                runCatching { raf?.close() }
                runCatching { am?.clearCommunicationDevice() }
                runCatching { am?.mode = previousMode }
                running.set(false)
            }
        }
    }

    /**
     * VAD 収録の開始。発話検出までは捨て、発話後の無音 1.2 秒・最大 30 秒・[stop] のいずれかで WAV を返す。
     * SCO 端末が繋がっていればグラスのマイク、無ければ端末内蔵マイクを使う。
     */
    fun captureVadAsync(ctx: Context, onResult: (ByteArray?) -> Unit) {
        if (!running.compareAndSet(false, true)) {
            G5BleTransport.log("MIC busy")
            onResult(null)
            return
        }
        thread(name = "g5-mic-vad") {
            val am = ctx.getSystemService(AudioManager::class.java)
            var rec: AudioRecord? = null
            var wav: ByteArray? = null
            var scoIn: AudioDeviceInfo? = null
            val previousMode = runCatching { am.mode }.getOrDefault(AudioManager.MODE_NORMAL)
            try {
                val sco = scoDevice(am)
                if (sco != null) {
                    val ok = runCatching { am?.setCommunicationDevice(sco) == true }.getOrDefault(false)
                    if (ok && am != null) runCatching { am.mode = AudioManager.MODE_IN_COMMUNICATION }
                    // SCO リンクが張れるまで待つ。失敗（ok=false）や stop() なら待たずに内蔵マイクへ
                    var waited = 0
                    while (ok && running.get() && waited < SCO_WAIT_MS &&
                        (am?.communicationDevice?.type ?: AudioDeviceInfo.TYPE_UNKNOWN) != AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                    ) {
                        Thread.sleep(100)
                        waited += 100
                    }
                    scoIn = am?.getDevices(AudioManager.GET_DEVICES_INPUTS)
                        ?.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                    G5BleTransport.log("MIC vad sco=${sco.productName} set=$ok waited=${waited}ms")
                } else {
                    G5BleTransport.log("MIC vad no SCO device: fallback to phone mic")
                }
                val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                if (minBuf <= 0) {
                    G5BleTransport.log("MIC vad bad min buffer $minBuf")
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
                        G5BleTransport.log("MIC vad init failed state=${created.state}")
                    } else {
                        if (scoIn != null) {
                            runCatching { created.setPreferredDevice(scoIn) }
                            Thread.sleep(800)
                        }
                        val vad = EnergyVad()
                        val pcm = ByteArrayOutputStream()
                        val buf = ShortArray(RATE / 50) // 20ms
                        created.startRecording()
                        G5BleTransport.log("MIC vad start routed=${created.routedDevice?.productName} state=${created.recordingState}")
                        while (running.get()) {
                            val n = try {
                                created.read(buf, 0, buf.size)
                            } catch (e: Exception) {
                                G5BleTransport.log("MIC vad read ERR ${e.javaClass.simpleName}")
                                break
                            }
                            if (n < 0) {
                                // 負の戻りが続くと vad も時間も進まず CPU 100% の無限ループになる
                                G5BleTransport.log("MIC vad read $n: stop")
                                break
                            }
                            if (n == 0) continue
                            val signal = vad.feed(buf, n)
                            if (vad.started) pcm.write(buf.toPcm16(n))
                            if (signal == EnergyVad.Signal.STOP) break
                        }
                        val data = pcm.toByteArray()
                        if (data.isNotEmpty()) wav = Wav.pcm16(data, RATE)
                        G5BleTransport.log("MIC vad done samples=${data.size / 2} wav=${wav?.size ?: 0}")
                    }
                }
            } catch (e: SecurityException) {
                G5BleTransport.log("MIC no permission")
            } catch (e: Exception) {
                G5BleTransport.log("MIC vad error ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                runCatching { if (rec?.recordingState == AudioRecord.RECORDSTATE_RECORDING) rec?.stop() }
                runCatching { rec?.release() }
                runCatching { am?.clearCommunicationDevice() }
                runCatching { am?.mode = previousMode }
                running.set(false)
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

    private fun writeWavHeader(raf: RandomAccessFile, samples: Long) {
        val data = samples * 2
        val h = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()).putInt((36 + data).toInt()).put("WAVE".toByteArray())
        h.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(RATE).putInt(RATE * 2).putShort(2).putShort(16)
        h.put("data".toByteArray()).putInt(data.toInt())
        raf.seek(0)
        raf.write(h.array())
    }

    /** SCO リンクが張れるまでの待ち上限。 */
    private const val SCO_WAIT_MS = 3_000L
}
