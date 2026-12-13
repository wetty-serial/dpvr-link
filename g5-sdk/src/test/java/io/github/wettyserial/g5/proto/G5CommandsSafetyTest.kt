// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.proto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 禁止 CMD（設定変更・工場出荷・再起動・OTA）が G5Commands に定義されていないことを、
 * 定数のリフレクションとソース走査の両方で確かめる。
 */
class G5CommandsSafetyTest {

    // 禁止リストの正本は G5ForbiddenCommand。0x60（再起動）・0x02（録画長）・0x70（音量）・0x01（LED 明るさ、2026-12-13）は利用者の明示許可で除外済み
    private val forbidden = G5ForbiddenCommand.entries.map { it.cmd }.toSet()

    @Test
    fun forbiddenListMatches() {
        assertEquals(setOf(0x04, 0x14, 0x61, 0x62, 0x63, 0x65, 0x72), forbidden)
    }

    @Test
    fun transportRejectsForbidden() {
        for (cmd in forbidden) {
            assertTrue(G5ForbiddenCommand.isForbiddenFrame(G5Frame.encode(cmd, byteArrayOf(0))))
        }
        assertFalse(G5ForbiddenCommand.isForbiddenFrame(G5Commands.battery()))
        assertFalse(G5ForbiddenCommand.isForbiddenFrame(G5Commands.reboot()))
    }

    @Test
    fun noForbiddenCommandConstant() {
        val intConstants = G5Commands::class.java.declaredFields.filter { it.type == Int::class.javaPrimitiveType }
        assertTrue("G5Commands に int 定数が無い", intConstants.isNotEmpty())
        for (field in intConstants) {
            field.isAccessible = true
            val value = field.getInt(G5Commands)
            assertFalse("禁止 CMD を定数定義: ${field.name}=0x%02X".format(value), value in forbidden)
        }
    }

    @Test
    fun noFrameBuilderSendsForbiddenCommand() {
        val frames = listOf(
            G5Commands.battery(),
            G5Commands.version(),
            G5Commands.project(),
            G5Commands.photo(G5Commands.PHOTO_SAVE),
            G5Commands.photo(G5Commands.PHOTO_SEND),
            G5Commands.videoStart(),
            G5Commands.videoStop(),
            G5Commands.audioRecStart(),
            G5Commands.audioRecStop(),
            G5Commands.wifiStart(G5Commands.MODE_AP),
            G5Commands.wifiStart(G5Commands.MODE_P2P),
            G5Commands.liveStart(G5Commands.MODE_AP),
            G5Commands.liveStart(G5Commands.MODE_P2P),
            G5Commands.downloadDone(0x30, 0x01),
            G5Commands.volumeSet(VolumeTarget.MEDIA, 0),
            G5Commands.ledBrightness(0x30),
        ) + G5Commands.statusFrames() + G5Commands.QUERY_SAFE.map { G5Commands.query(it) }

        for (frame in frames) {
            val cmd = G5Frame.decode(frame)!!.first
            assertFalse("禁止 CMD を送信定義: 0x%02X".format(cmd), cmd in forbidden)
        }
    }

    @Test
    fun mainSourcesDefineNoForbiddenCommandByte() {
        val root = listOf(File("src/main/java"), File("app/src/main/java")).firstOrNull { it.isDirectory }
        assertTrue("app/src/main/java が見つからない", root != null)
        val files = root!!.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue("main のソースが無い", files.isNotEmpty())

        // 全ファイルの const val を名前 → 値で集める（別ファイルの定数を encode に渡す場合に備える）
        val constPattern = Regex("""\bconst\s+val\s+([A-Za-z_]\w*)\s*(?::\s*Int\s*)?=\s*0x([0-9a-fA-F]{1,8})""")
        val constants = HashMap<String, Int>()
        for (f in files) {
            for (m in constPattern.findAll(f.readText())) constants[m.groupValues[1]] = m.groupValues[2].toInt(16)
        }

        // CMD として書かれる位置は G5Frame.encode の第 1 引数だけ。DATA の 0x00/0x01 は対象外。
        // 小文字の識別子は仮引数 (query(cmd) の cmd など) で、値域は QUERY_SAFE と実行時検査が受け持つ。
        val encodeArg = Regex("""G5Frame\.encode\(\s*(0x[0-9a-fA-F]{1,8}|[A-Za-z_]\w*)""")
        val hits = mutableListOf<String>()
        for (f in files) {
            for (m in encodeArg.findAll(f.readText())) {
                val raw = m.groupValues[1]
                val value = if (raw.startsWith("0x")) raw.substring(2).toInt(16)
                else if (raw.first().isUpperCase()) constants[raw]
                else continue
                assertTrue("encode の CMD 定数を解決できない: $raw (${f.name})", value != null)
                if (value in forbidden) hits += "${f.name}: $raw=0x%02X".format(value)
            }
        }
        assertTrue("main のソースに禁止 CMD の送信定義: $hits", hits.isEmpty())
    }
}
