package com.clipbridge.app

import com.clipbridge.app.data.LocalMediaStore
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LocalMediaStoreTest {

    private lateinit var tempDir: File
    private var nowMs: Long = 1_735_000_000_000L
    private lateinit var store: LocalMediaStore

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("clipbridge-media-test-").toFile()
        nowMs = 1_735_000_000_000L
        store = LocalMediaStore(tempDir, clockMs = { nowMs })
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun atomicSaveReadAndDeleteWorkAndLeaveNoTempFile() {
        val id = "11111111-2222-3333-4444-555555555555"
        val bytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4)
        val expectedHash = LocalMediaStore.sha256Hex(bytes)

        val (file, actualHash) = store.save(id, "image/png", bytes, expectedHash)
        assertEquals(expectedHash, actualHash)
        assertEquals("$id.png", file.name)
        assertTrue(file.exists())
        assertFalse(File(tempDir, "$id.png.tmp").exists())
        assertArrayEquals(bytes, store.readBytes(id))
        assertEquals(file.absolutePath, store.getFile(id)?.absolutePath)

        assertTrue(store.delete(id))
        assertNull(store.getFile(id))
        assertNull(store.readBytes(id))
        assertFalse(store.delete(id))
    }

    @Test
    fun saveRejectsHashMismatchAndUnsupportedMimeAndOversizedPayload() {
        val id = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"
        val bytes = byteArrayOf(1, 2, 3, 4)

        try {
            store.save(id, "image/png", bytes, expectedHash = "0000000000000000")
            fail("Expected hash mismatch exception")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        assertNull(store.getFile(id))

        try {
            store.save(id, "application/pdf", bytes)
            fail("Expected unsupported mime exception")
        } catch (_: IllegalArgumentException) {
            // expected
        }

        val oversized = ByteArray(LocalMediaStore.MAX_IMAGE_BYTES + 1)
        try {
            store.save(id, "image/jpeg", oversized)
            fail("Expected oversized exception")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun validateMediaIdBlocksPathTraversalAndInvalidCharacters() {
        assertTrue(LocalMediaStore.validateMediaId("550e8400-e29b-41d4-a716-446655440000"))
        assertTrue(LocalMediaStore.validateMediaId("abcdef0123456789"))
        assertFalse(LocalMediaStore.validateMediaId("../secret"))
        assertFalse(LocalMediaStore.validateMediaId("..\\secret"))
        assertFalse(LocalMediaStore.validateMediaId("550e8400/../../etc/passwd"))
        assertFalse(LocalMediaStore.validateMediaId("short"))
        assertFalse(LocalMediaStore.validateMediaId("bad_chars_here!"))
        assertNull(store.getFile("../evil"))
        assertFalse(store.delete("../evil"))
    }

    @Test
    fun pruneRemovesExpiredAndOverQuotaNonPinnedWhilePreservingPinned() {
        val dayMs = 86_400_000L
        val idPinnedOld = "00000000-0000-0000-0000-000000000001"
        val idExpired = "00000000-0000-0000-0000-000000000002"
        val idOldest = "00000000-0000-0000-0000-000000000003"
        val idMiddle = "00000000-0000-0000-0000-000000000004"
        val idNewest = "00000000-0000-0000-0000-000000000005"

        val chunk100 = ByteArray(100) { 1 }
        val chunk100b = ByteArray(100) { 2 }
        val chunk100c = ByteArray(100) { 3 }

        nowMs = 100L * dayMs
        store.save(idPinnedOld, "image/png", chunk100)
        store.save(idExpired, "image/jpeg", chunk100b)

        nowMs = 135L * dayMs
        store.save(idOldest, "image/webp", chunk100)
        nowMs = 136L * dayMs
        store.save(idMiddle, "image/png", chunk100b)
        nowMs = 137L * dayMs
        store.save(idNewest, "image/png", chunk100c)

        // Now = day 140: idPinnedOld & idExpired are 40 days old (>30d); maxBytes = 200 keeps idMiddle & idNewest.
        val removed = store.prune(
            nowMs = 140L * dayMs,
            protectedMediaIds = setOf(idPinnedOld),
            maxBytes = 200L,
            maxAgeDays = 30L
        )

        assertEquals(2, removed)
        assertNotNull("Pinned old image must never be pruned", store.getFile(idPinnedOld))
        assertNull("Expired non-pinned image must be pruned", store.getFile(idExpired))
        assertNull("Oldest non-pinned image exceeding maxBytes must be pruned", store.getFile(idOldest))
        assertNotNull(store.getFile(idMiddle))
        assertNotNull(store.getFile(idNewest))
    }

    @Test
    fun deleteUnreferencedHonorsTenMinuteGraceWindowAndProtectedIds() {
        val keepId = "10000000-0000-0000-0000-000000000001"
        val orphanId = "20000000-0000-0000-0000-000000000002"
        val pendingId = "30000000-0000-0000-0000-000000000003"
        store.save(keepId, "image/png", byteArrayOf(1, 2, 3))
        store.save(orphanId, "image/jpeg", byteArrayOf(4, 5, 6))
        store.save(pendingId, "image/png", byteArrayOf(7, 8, 9))

        // Within 10-minute grace window: orphan must NOT be deleted.
        assertEquals(
            0,
            store.deleteUnreferenced(
                referencedMediaIds = setOf(keepId),
                nowMs = nowMs + LocalMediaStore.ORPHAN_GRACE_MS - 1L,
                protectedMediaIds = setOf(pendingId)
            )
        )
        assertNotNull(store.getFile(orphanId))
        assertNotNull(store.getFile(pendingId))

        // At >= 10-minute grace window: unreferenced non-protected orphan IS deleted; pendingId is protected.
        val revBefore = store.mediaRevision.value
        assertEquals(
            1,
            store.deleteUnreferenced(
                referencedMediaIds = setOf(keepId),
                nowMs = nowMs + LocalMediaStore.ORPHAN_GRACE_MS,
                protectedMediaIds = setOf(pendingId)
            )
        )
        assertEquals(revBefore + 1L, store.mediaRevision.value)
        assertNotNull(store.getFile(keepId))
        assertNull(store.getFile(orphanId))
        assertNotNull(store.getFile(pendingId))
    }

    @Test
    fun mediaRevisionIncrementsOnSaveAndDeleteAndMimeNormalizationMatchesWindows() {
        assertEquals(0L, store.mediaRevision.value)
        val id = "40000000-0000-0000-0000-000000000004"

        store.save(id, " image/png ; charset=utf-8 ", byteArrayOf(1, 2, 3))
        assertEquals(1L, store.mediaRevision.value)

        // Overwrite same mediaId updates revision and leaves no .tmp file.
        store.save(id, "IMAGE/JPEG; quality=88", byteArrayOf(4, 5, 6))
        assertEquals(2L, store.mediaRevision.value)
        assertFalse(File(tempDir, "$id.jpg.tmp").exists())
        assertNull(File(tempDir, "$id.png").takeIf { it.exists() })

        assertTrue(store.delete(id))
        assertEquals(3L, store.mediaRevision.value)
        assertFalse(store.delete(id))
        assertEquals(3L, store.mediaRevision.value)

        assertEquals("image/png", LocalMediaStore.normalizeMimeType("  image/png ; charset=utf-8 "))
        assertEquals("image/jpeg", LocalMediaStore.normalizeMimeType("IMAGE/JPEG;foo=bar"))
        assertEquals("image/webp", LocalMediaStore.normalizeMimeType("image/webp"))
        assertNull(LocalMediaStore.normalizeMimeType("image/jpg"))
        assertNull(LocalMediaStore.normalizeMimeType("  "))

        try {
            store.save(id, "image/jpg", byteArrayOf(1, 2))
            fail("Expected image/jpg to be rejected")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }
}
