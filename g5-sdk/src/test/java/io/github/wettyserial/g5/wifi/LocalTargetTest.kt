package io.github.wettyserial.g5.wifi

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Test

class LocalTargetTest {
    @Test
    fun sameNameDifferentSize_getsNewNameInsteadOfOverwrite() {
        // グラスは取り込み後の削除で番号を振り直すので、同名の別ファイルが来る
        val dir = Files.createTempDirectory("dl").toFile()
        val old = java.io.File(dir, "IMAG0001.JPG").apply { writeBytes(ByteArray(10)) }
        assertEquals("IMAG0001_2.JPG", localTargetFor(old, 20).name)
        // 同名同サイズは取り込み済み
        assertEquals("IMAG0001.JPG", localTargetFor(old, 10).name)
        // 無ければそのまま
        assertEquals("IMAG0002.MP4", localTargetFor(java.io.File(dir, "IMAG0002.MP4"), 5).name)
        java.io.File(dir, "IMAG0001_2.JPG").writeBytes(ByteArray(20))
        assertEquals("IMAG0001_2.JPG", localTargetFor(old, 20).name)
        assertEquals("IMAG0001_3.JPG", localTargetFor(old, 30).name)
    }
}
