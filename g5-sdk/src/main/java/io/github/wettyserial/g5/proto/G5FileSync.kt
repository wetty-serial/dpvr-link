// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.proto

import java.io.ByteArrayOutputStream
import java.util.BitSet

/**
 * aa15 の 5258 フレーム(52 58 | LEN(2) | CMD | … | CHK | 58 52)を組み立ててファイルにする。
 * 0x97 開始 [総長 4B, 種別 1B] / 0x98 データ [アドレス 4B BE, 本体] / 0x99 終了 [00]。
 * LEN = CMD〜CHK のバイト数、CHK = (CMD + Σ本体) & 0xFF（実機フレームで確認）。
 * 1 フレームが複数の通知に分かれる・1 通知に複数フレームが入る、のどちらにも耐えるようバッファで切り出す。
 * 壊れた LEN や範囲外アドレスで例外を投げない（BLE の Binder スレッドで呼ばれる）。
 * グラスは再送しない。リンクが遅いとデータ通知が丸ごと抜けることがある（実機 2026-12-13）ので、
 * 受け取ったバイト範囲を数え、抜けがあれば complete=false で渡す。
 */
internal class G5FileSync(
    private val log: (String) -> Unit,
    private val onFile: (type: Int, data: ByteArray, complete: Boolean) -> Unit,
) {
    private val buf = ByteArrayOutputStream()
    private var total = 0; private var type = 0
    private var file = ByteArray(0)
    /** 実際に書き込んだ終端。受信バイト数だと再送・欠損でずれるため最大アドレスで持つ。 */
    private var maxEnd = 0
    /** 受け取ったバイト位置。抜け（0 埋めのまま）を見分ける。 */
    private var covered = BitSet()

    fun feed(chunk: ByteArray) {
        if (chunk.isNotEmpty()) buf.write(chunk)
        while (true) {
            val b = buf.toByteArray()
            val start = indexOf(b, 0x52, 0x58, 0)
            if (start < 0) {
                // ヘッダが通知境界で分断された: 末尾の 0x52 だけ残して次の通知と連結する
                buf.reset()
                if (b.isNotEmpty() && b[b.size - 1].toInt() and 0xFF == 0x52) buf.write(0x52)
                return
            }
            if (b.size < start + 5) return
            val len = ((b[start + 2].toInt() and 0xFF) shl 8) or (b[start + 3].toInt() and 0xFF)
            // 候補: LEN が CMD〜CHK の長さ / 末尾まで含む長さ。どれでも末尾 58 52 で確かめる
            val end = listOf(start + 4 + len, start + 4 + len + 2, start + 2 + len)
                .firstOrNull { it + 2 <= b.size && b[it].toInt() and 0xFF == 0x58 && b[it + 1].toInt() and 0xFF == 0x52 }
            if (end == null) {
                if (b.size - start > 4 + len + 8) { log("SYNC drop: tail not found len=$len"); reset(b, start + 2) }
                return
            }
            // end - 1 が CHK。本体が無い/短すぎるフレームは捨てる
            if (end - 1 < start + 5) { log("SYNC drop: short len=$len"); reset(b, end + 2); continue }
            val cmd = b[start + 4].toInt() and 0xFF
            val body = b.copyOfRange(start + 5, end - 1)
            val chk = b[end - 1].toInt() and 0xFF
            if (!checksumOk(cmd, body, chk)) {
                log("SYNC drop: chk cmd=0x%02X body=%d".format(cmd, body.size))
                reset(b, end + 2)
                continue
            }
            handle(cmd, body)
            reset(b, end + 2)
        }
    }

    private fun checksumOk(cmd: Int, body: ByteArray, chk: Int): Boolean {
        var sum = cmd
        for (x in body) sum = (sum + (x.toInt() and 0xFF)) and 0xFF
        return sum == chk
    }

    private fun reset(b: ByteArray, from: Int) { buf.reset(); if (from < b.size) buf.write(b, from, b.size - from) }

    private fun handle(cmd: Int, body: ByteArray) {
        when (cmd) {
            0x97 -> {
                if (body.size < 5) { log("SYNC start ignored: body=${body.size}"); return }
                val size = be32(body, 0)
                if (size !in 1..MAX_FILE_BYTES) {
                    log("SYNC start refused total=$size")
                    total = 0; file = ByteArray(0); maxEnd = 0; covered = BitSet()
                    return
                }
                total = size; type = body[4].toInt() and 0xFF
                file = ByteArray(total); maxEnd = 0; covered = BitSet(total)
                log("SYNC start total=$total type=$type")
            }
            0x98 -> {
                if (file.isEmpty()) { log("SYNC data ignored: no start body=${body.size}"); return }
                if (body.size < 5) { log("SYNC data ignored: body=${body.size}"); return }
                val addr = be32(body, 0); val n = body.size - 4
                if (addr < 0 || n <= 0 || addr.toLong() + n.toLong() > file.size.toLong()) {
                    log("SYNC data out of range addr=$addr n=$n total=$total")
                    return
                }
                System.arraycopy(body, 4, file, addr, n)
                maxEnd = maxOf(maxEnd, addr + n)
                covered.set(addr, addr + n)
            }
            0x99 -> {
                // 開始（0x97）を受けてから終了（0x99）が来る。初期値のまま呼ぶと空ファイルを通知してしまう
                if (total <= 0) { log("SYNC end ignored: no start"); return }
                val out = if (maxEnd >= total) file else file.copyOf(maxEnd)
                val missing = total - covered.cardinality()
                log("SYNC end received=$maxEnd/$total missing=$missing")
                onFile(type, out, missing == 0)
            }
            else -> log("SYNC cmd=0x%02X len=%d".format(cmd, body.size))
        }
    }

    private fun be32(b: ByteArray, o: Int) =
        ((b[o].toInt() and 0xFF) shl 24) or ((b[o + 1].toInt() and 0xFF) shl 16) or
            ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)

    private fun indexOf(b: ByteArray, x: Int, y: Int, from: Int): Int {
        for (i in from until b.size - 1) if (b[i].toInt() and 0xFF == x && b[i + 1].toInt() and 0xFF == y) return i
        return -1
    }

    private companion object {
        /** 実機の最大は約 2MB。壊れた総長で巨大配列を確保しないための上限。 */
        const val MAX_FILE_BYTES = 4_000_000
    }
}
