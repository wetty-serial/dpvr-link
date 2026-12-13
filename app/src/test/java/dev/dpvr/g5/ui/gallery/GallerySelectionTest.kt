package dev.dpvr.g5.ui.gallery

import io.github.wettyserial.g5.wifi.GlassFile
import org.junit.Assert.assertEquals
import org.junit.Test

class GallerySelectionTest {
    @Test
    fun toggleAddsAndRemovesPath() {
        val added = GallerySelection.toggle(emptySet(), "/a.jpg")
        assertEquals(setOf("/a.jpg"), added)

        val second = GallerySelection.toggle(added, "/b.mp4")
        assertEquals(setOf("/a.jpg", "/b.mp4"), second)

        val removed = GallerySelection.toggle(second, "/a.jpg")
        assertEquals(setOf("/b.mp4"), removed)

        val empty = GallerySelection.toggle(removed, "/b.mp4")
        assertEquals(emptySet<String>(), empty)
    }

    @Test
    fun toggleAllSelectsAllOrClearsWhenAlreadyAllSelected() {
        val visible = listOf("/a.jpg", "/b.mp4", "/c.wav")

        assertEquals(setOf("/a.jpg", "/b.mp4", "/c.wav"), GallerySelection.toggleAll(emptySet(), visible))
        assertEquals(setOf("/a.jpg", "/b.mp4", "/c.wav"), GallerySelection.toggleAll(setOf("/a.jpg"), visible))
        assertEquals(emptySet<String>(), GallerySelection.toggleAll(setOf("/a.jpg", "/b.mp4", "/c.wav"), visible))
        assertEquals(emptySet<String>(), GallerySelection.toggleAll(setOf("/a.jpg"), emptyList()))
    }

    @Test
    fun pruneDropsPathsOutsideVisibleList() {
        val selected = setOf("/a.jpg", "/b.mp4", "/gone.jpg")
        val visible = listOf("/a.jpg", "/c.wav")
        assertEquals(setOf("/a.jpg"), GallerySelection.prune(selected, visible))
        assertEquals(emptySet<String>(), GallerySelection.prune(emptySet(), visible))
    }

    @Test
    fun shareMimeTypeMatchesSingleOrMixedKinds() {
        assertEquals("image/*", GallerySelection.shareMimeType(listOf(GlassFile.Kind.PHOTO)))
        assertEquals("image/*", GallerySelection.shareMimeType(listOf(GlassFile.Kind.PHOTO, GlassFile.Kind.PHOTO)))
        assertEquals("video/*", GallerySelection.shareMimeType(listOf(GlassFile.Kind.VIDEO)))
        assertEquals("video/*", GallerySelection.shareMimeType(listOf(GlassFile.Kind.VIDEO, GlassFile.Kind.VIDEO)))
        assertEquals("audio/*", GallerySelection.shareMimeType(listOf(GlassFile.Kind.AUDIO)))
        assertEquals("*/*", GallerySelection.shareMimeType(listOf(GlassFile.Kind.PHOTO, GlassFile.Kind.VIDEO)))
        assertEquals("*/*", GallerySelection.shareMimeType(listOf(GlassFile.Kind.PHOTO, GlassFile.Kind.AUDIO)))
        assertEquals("*/*", GallerySelection.shareMimeType(listOf(GlassFile.Kind.VIDEO, GlassFile.Kind.AUDIO)))
        assertEquals("*/*", GallerySelection.shareMimeType(emptyList()))
    }
}
