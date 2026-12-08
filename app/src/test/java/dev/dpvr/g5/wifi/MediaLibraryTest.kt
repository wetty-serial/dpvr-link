package dev.dpvr.g5.wifi

import io.github.wettyserial.g5.wifi.GlassFile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class MediaLibraryTest {

    @Test
    fun editedFileNameAppendsTimestampAndNormalizesExtension() {
        assertEquals(
            "IMAG0002_edit_20261207_120000.jpg",
            MediaLibrary.editedFileName("IMAG0002.JPG", "jpg", "20261207_120000"),
        )
        assertEquals(
            "IMAG0007_edit_20261207_120000.mp4",
            MediaLibrary.editedFileName("IMAG0007.MP4", ".mp4", "20261207_120000"),
        )
    }

    @Test
    fun reEditingReplacesTheOldTimestampInsteadOfGrowingTheName() {
        assertEquals(
            "IMAG0002_edit_20261208_010101.jpg",
            MediaLibrary.editedFileName(
                "IMAG0002_edit_20261207_120000.jpg",
                "jpg",
                "20261208_010101",
            ),
        )
        assertEquals(
            "photo_edit_20261208_010101.jpg",
            MediaLibrary.editedFileName("photo_edit_20261207_120000.jpg", "jpg", "20261208_010101"),
        )
    }

    @Test
    fun tempFileNameIsHiddenTmpWithMillis() {
        assertEquals(
            ".tmp_20261207_120000_123.jpg",
            MediaLibrary.tempFileName("jpg", "20261207_120000_123"),
        )
        assertTrue(MediaLibrary.tempFileName("mp4", "20261207_120000_123").startsWith("."))
    }

    @Test
    fun isEditedDetectsEditMarkerOnly() {
        assertTrue(MediaLibrary.isEdited("IMAG0002_edit_20261207_120000.jpg"))
        assertFalse(MediaLibrary.isEdited("IMAG0002.JPG"))
        assertFalse(MediaLibrary.isEdited("IMAG0002_copy_20261207_120000.jpg"))
        assertFalse(MediaLibrary.isEdited(".tmp_20261207_120000_123.jpg"))
    }

    @Test
    fun uniqueNameAvoidsOverwritingTheSameSecond() {
        val dir = Files.createTempDirectory("media").toFile()
        try {
            val first = MediaLibrary.uniqueName(dir, "IMAG0002_edit_20261207_120000.jpg")
            assertEquals("IMAG0002_edit_20261207_120000.jpg", first.name)
            first.writeText("x")

            val second = MediaLibrary.uniqueName(dir, "IMAG0002_edit_20261207_120000.jpg")

            assertEquals("IMAG0002_edit_20261207_120000_2.jpg", second.name)
            // 連番は既存と衝突しない（作成はしない）
            assertFalse(second.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun liveRecordingIsNotAGlassFile() {
        assertTrue(MediaLibrary.isLiveRecording("LIVE_20261207_120000.mp4"))
        assertFalse(MediaLibrary.isLiveRecording("IMAG0002.MP4"))
        assertTrue(LocalMedia(File("/tmp/LIVE_20261207_120000.mp4"), GlassFile.Kind.VIDEO).isLiveRecording)
    }

    @Test
    fun localMediaExposesIsEdited() {
        val edited = LocalMedia(File("/tmp/IMAG0002_edit_20261207_120000.jpg"), GlassFile.Kind.PHOTO)
        val original = LocalMedia(File("/tmp/IMAG0002.JPG"), GlassFile.Kind.PHOTO)
        assertTrue(edited.isEdited)
        assertFalse(original.isEdited)
    }
}
