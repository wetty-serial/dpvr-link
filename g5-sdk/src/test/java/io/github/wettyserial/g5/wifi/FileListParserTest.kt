// SPDX-License-Identifier: Apache-2.0
package io.github.wettyserial.g5.wifi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FileListParserTest {

    /** 実機の 3015 応答と同じ並び（NAME/SIZE/FPATH）を再現したサンプル。 */
    private val sample = """
        <?xml version="1.0" encoding="UTF-8"?>
        <FileList>
          <File>
            <NAME>IMAG0001.JPG</NAME>
            <SIZE>812345</SIZE>
            <FPATH>/DCIM/100HUNTI/IMAG0001.JPG</FPATH>
          </File>
          <File>
            <NAME>IMAG0002.MP4</NAME>
            <SIZE>10485760</SIZE>
            <FPATH>/DCIM/100HUNTI/IMAG0002.MP4</FPATH>
          </File>
          <File>
            <NAME>IMAG0003.WAV</NAME>
            <SIZE>7340032</SIZE>
            <FPATH>/DCIM/100HUNTI/IMAG0003.WAV</FPATH>
          </File>
        </FileList>
    """.trimIndent()

    @Test
    fun parsesNameSizePathAndKind() {
        val files = FileListParser.parse(sample)

        assertEquals(3, files.size)
        assertEquals(listOf("IMAG0001.JPG", "IMAG0002.MP4", "IMAG0003.WAV"), files.map { it.name })
        assertEquals(listOf(812345L, 10485760L, 7340032L), files.map { it.size })
        assertEquals(GlassFile.Kind.PHOTO, files[0].kind)
        assertEquals(GlassFile.Kind.VIDEO, files[1].kind)
        assertEquals(GlassFile.Kind.AUDIO, files[2].kind)
        assertEquals("/DCIM/100HUNTI/IMAG0002.MP4", files[1].path)
    }

    @Test
    fun missingFpathFallsBackToDefaultDir() {
        val xml = "<FILE><NAME>IMAG0007.JPG</NAME><SIZE>100</SIZE></FILE>"

        val file = FileListParser.parse(xml).single()

        assertEquals("/DCIM/100HUNTI/IMAG0007.JPG", file.path)
        assertEquals(100L, file.size)
    }

    @Test
    fun windowsStyleFpathIsNormalised() {
        val xml = "<file><name>IMAG0008.JPG</name><size>5</size><fpath>A:\\DCIM\\100HUNTI\\IMAG0008.JPG</fpath></file>"

        val file = FileListParser.parse(xml).single()

        assertEquals("/DCIM/100HUNTI/IMAG0008.JPG", file.path)
        assertEquals(GlassFile.Kind.PHOTO, file.kind)
    }

    @Test
    fun escapesXmlEntities() {
        val xml = "<FILE><NAME>A&amp;B.JPG</NAME><SIZE>1</SIZE></FILE>"

        assertEquals("A&B.JPG", FileListParser.parse(xml).single().name)
    }

    @Test
    fun responseWithoutFileElementsPairsFieldsByOrder() {
        val xml = "<LIST><NAME>IMAG0001.JPG</NAME><SIZE>11</SIZE><NAME>IMAG0002.JPG</NAME><SIZE>22</SIZE></LIST>"

        val files = FileListParser.parse(xml)

        assertEquals(listOf("IMAG0001.JPG" to 11L, "IMAG0002.JPG" to 22L), files.map { it.name to it.size })
    }

    @Test
    fun blankOrGarbageReturnsEmpty() {
        assertTrue(FileListParser.parse("").isEmpty())
        assertTrue(FileListParser.parse("   ").isEmpty())
        assertTrue(FileListParser.parse("<html><body>error</body></html>").isEmpty())
    }

    @Test
    fun fileListRootElementIsNotMistakenForAFile() {
        // <FILELIST> は <FILE を含むので、開始タグの一致だけで中身を拾うと全件が 1 件目に化ける
        val xml = """
            <FILELIST>
              <FILE>
                <NAME>IMAG0001.JPG</NAME><SIZE>11</SIZE><FPATH>/DCIM/100HUNTI/IMAG0001.JPG</FPATH>
              </FILE>
              <FILE>
                <NAME>IMAG0002.JPG</NAME><SIZE>22</SIZE><FPATH>/DCIM/100HUNTI/IMAG0002.JPG</FPATH>
              </FILE>
            </FILELIST>
        """.trimIndent()

        val files = FileListParser.parse(xml)

        assertEquals(listOf("IMAG0001.JPG" to 11L, "IMAG0002.JPG" to 22L), files.map { it.name to it.size })
    }

    @Test
    fun doubleEscapedEntitiesAreDecodedOnce() {
        // &amp;lt; は 1 回だけ戻す（二重展開すると "<" という別名になる）
        val xml = "<FILE><NAME>a&amp;lt;b.JPG</NAME><SIZE>1</SIZE></FILE>"

        assertEquals("a&lt;b.JPG", FileListParser.parse(xml).single().name)
    }

    @Test
    fun pathTraversalNamesAreRejected() {
        val xml = """
            <FILELIST>
              <FILE><NAME>../../evil.txt</NAME><SIZE>1</SIZE></FILE>
              <FILE><NAME>/data/local/tmp/evil.jpg</NAME><SIZE>1</SIZE></FILE>
              <FILE><NAME>..\..\evil.jpg</NAME><SIZE>1</SIZE></FILE>
              <FILE><NAME>.hidden.jpg</NAME><SIZE>1</SIZE></FILE>
              <FILE><NAME>IMAG0009.JPG</NAME><SIZE>9</SIZE></FILE>
            </FILELIST>
        """.trimIndent()

        val files = FileListParser.parse(xml)

        assertEquals(listOf("IMAG0009.JPG"), files.map { it.name })
    }

    @Test
    fun safeFileNameAcceptsPlainNamesOnly() {
        assertEquals("IMAG0001.JPG", safeFileName(" IMAG0001.JPG "))
        assertEquals(null, safeFileName("../a.jpg"))
        assertEquals(null, safeFileName("a/b.jpg"))
        assertEquals(null, safeFileName("a\\b.jpg"))
        assertEquals(null, safeFileName(".hidden"))
        assertEquals(null, safeFileName(""))
    }

    @Test
    fun mediaKindByExtension() {
        assertEquals(GlassFile.Kind.PHOTO, mediaKind("a.jpg"))
        assertEquals(GlassFile.Kind.VIDEO, mediaKind("a.mp4"))
        assertEquals(GlassFile.Kind.AUDIO, mediaKind("a.wav"))
        assertEquals(GlassFile.Kind.PHOTO, mediaKind("unknown"))
    }
}
