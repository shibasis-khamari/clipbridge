package com.clipbridge.app

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.clipbridge.app.core.ClipItem
import com.clipbridge.app.core.ContentType
import com.clipbridge.app.core.HistoryFilter
import com.clipbridge.app.core.PairingAuth
import com.clipbridge.app.core.PairingPayload
import com.clipbridge.app.core.TextClassifier
import com.clipbridge.app.data.HistoryDatabase
import com.clipbridge.app.data.HistoryRepository
import com.clipbridge.app.data.SecurePrefs
import com.clipbridge.app.data.ValueCipher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HistoryMergeTest {

    private lateinit var context: Context
    private lateinit var db: HistoryDatabase
    private lateinit var repo: HistoryRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, HistoryDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = HistoryRepository(db)
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun makeItem(
        id: String,
        originDeviceId: String = "laptop-1",
        seq: Long = 1L,
        contentType: ContentType = ContentType.TEXT,
        text: String = "hello",
        createdAtMs: Long = 1_000L,
        isPinned: Boolean = false,
        isDeleted: Boolean = false,
        deletedAtMs: Long? = null,
        updatedAtMs: Long? = null
    ): ClipItem {
        val normalized = TextClassifier.normalizeNewlines(text)
        return ClipItem(
            id = id,
            originDeviceId = originDeviceId,
            seq = seq,
            contentType = contentType,
            text = normalized,
            contentHash = TextClassifier.computeHash(normalized),
            createdAtMs = createdAtMs,
            isPinned = isPinned,
            isDeleted = isDeleted,
            deletedAtMs = deletedAtMs,
            updatedAtMs = updatedAtMs ?: createdAtMs
        )
    }

    @Test
    fun persistenceSurvivesReopenAndAllocateNextSeqSurvivesRestarts() {
        val dbFile = File.createTempFile("clipbridge-history-", ".db", context.cacheDir)
        try {
            val firstDb = Room.databaseBuilder(context, HistoryDatabase::class.java, dbFile.absolutePath)
                .allowMainThreadQueries()
                .build()
            val firstRepo = HistoryRepository(firstDb)

            val seq1 = firstRepo.allocateNextSeq("laptop-1")
            val seq2 = firstRepo.allocateNextSeq("laptop-1")
            val phoneSeq1 = firstRepo.allocateNextSeq("phone-1")

            assertEquals(1L, seq1)
            assertEquals(2L, seq2)
            assertEquals(1L, phoneSeq1)

            assertTrue(firstRepo.upsertItem(makeItem("id-1", "laptop-1", seq1, text = "first", createdAtMs = 1000L)).inserted)
            assertTrue(firstRepo.upsertItem(makeItem("id-2", "laptop-1", seq2, text = "second", createdAtMs = 2000L)).inserted)
            assertTrue(firstRepo.upsertItem(makeItem("id-p10", "phone-1", 10L, text = "from phone", createdAtMs = 2500L)).inserted)
            firstDb.close()

            val reopenedDb = Room.databaseBuilder(context, HistoryDatabase::class.java, dbFile.absolutePath)
                .allowMainThreadQueries()
                .build()
            val reopenedRepo = HistoryRepository(reopenedDb)
            try {
                assertEquals(3L, reopenedRepo.allocateNextSeq("laptop-1"))
                assertEquals(11L, reopenedRepo.allocateNextSeq("phone-1"))

                val items = reopenedRepo.search("", HistoryFilter.ALL)
                assertEquals(3, items.size)
                assertEquals("from phone", items[0].text)
                assertEquals("second", items[1].text)
                assertEquals("first", items[2].text)
            } finally {
                reopenedDb.close()
            }
        } finally {
            dbFile.delete()
        }
    }

    @Test
    fun topItemDedupUpdatesTimestampsWithoutDuplicatingWhileOlderIdenticalCopyInserts() {
        val first = makeItem("id-1", "laptop-1", 1L, text = "alpha", createdAtMs = 1000L, isPinned = true)
        assertTrue(repo.upsertItem(first).inserted)

        val duplicateTop = makeItem("id-2", "phone-1", 1L, text = "alpha", createdAtMs = 2000L, isPinned = false, updatedAtMs = 2500L)
        val dedupResult = repo.upsertItem(duplicateTop)

        assertFalse(dedupResult.inserted)
        assertTrue(dedupResult.deduplicated)
        assertFalse(dedupResult.skippedByWatermark)
        assertNotNull(dedupResult.item)
        assertEquals("id-1", dedupResult.item!!.id)
        assertEquals(2000L, dedupResult.item!!.createdAtMs)
        assertEquals(2500L, dedupResult.item!!.updatedAtMs)
        assertTrue(dedupResult.item!!.isPinned)
        assertEquals(1, repo.search("", HistoryFilter.ALL).size)

        assertTrue(repo.upsertItem(makeItem("id-3", "laptop-1", 2L, text = "beta", createdAtMs = 3000L)).inserted)

        val olderCopyAgain = makeItem("id-4", "laptop-1", 3L, text = "alpha", createdAtMs = 4000L)
        val insertResult = repo.upsertItem(olderCopyAgain)

        assertTrue(insertResult.inserted)
        assertFalse(insertResult.deduplicated)
        assertEquals(3, repo.search("", HistoryFilter.ALL).size)
        assertEquals("id-4", repo.getLatestItem()?.id)
    }

    @Test
    fun replaySameIdOrSameOriginSeqIsIdempotentAndDoesNotModifyCreatedAt() {
        val original = makeItem("id-1", "phone-1", 7L, text = "payload", createdAtMs = 1000L, updatedAtMs = 1000L)
        assertTrue(repo.upsertItem(original).inserted)

        val replaySameId = makeItem("id-1", "phone-1", 7L, text = "payload", createdAtMs = 5000L, updatedAtMs = 5000L)
        val resultById = repo.upsertItem(replaySameId)
        assertFalse(resultById.inserted)
        assertTrue(resultById.deduplicated)
        assertFalse(resultById.skippedByWatermark)
        assertEquals(1000L, resultById.item?.createdAtMs)

        val replaySameOriginSeq = makeItem("id-different", "phone-1", 7L, text = "payload", createdAtMs = 9000L, updatedAtMs = 9000L)
        val resultByOriginSeq = repo.upsertItem(replaySameOriginSeq)
        assertFalse(resultByOriginSeq.inserted)
        assertTrue(resultByOriginSeq.deduplicated)
        assertFalse(resultByOriginSeq.skippedByWatermark)
        assertEquals("id-1", resultByOriginSeq.item?.id)
        assertEquals(1000L, resultByOriginSeq.item?.createdAtMs)

        assertEquals(1, repo.search("", HistoryFilter.ALL).size)
    }

    @Test
    fun clearUnpinnedRespectsWatermarkBoundariesPreservesPinnedAndPreventsResurrection() {
        val dbFile = File.createTempFile("clipbridge-wm-", ".db", context.cacheDir)
        try {
            val firstDb = Room.databaseBuilder(context, HistoryDatabase::class.java, dbFile.absolutePath)
                .allowMainThreadQueries()
                .build()
            val firstRepo = HistoryRepository(firstDb)

            assertEquals(0L, firstRepo.getLastClearedBeforeMs())
            firstRepo.upsertItem(makeItem("u-old", "laptop-1", 1L, text = "old unpinned", createdAtMs = 1000L))
            firstRepo.upsertItem(makeItem("u-eq", "phone-1", 1L, text = "boundary unpinned", createdAtMs = 2000L))
            firstRepo.upsertItem(makeItem("p-eq", "laptop-1", 2L, text = "boundary pinned", createdAtMs = 2000L, isPinned = true))
            firstRepo.upsertItem(makeItem("u-new", "laptop-1", 3L, text = "after boundary", createdAtMs = 2001L))

            assertEquals(2, firstRepo.applyClearUnpinned(2000L, "laptop-1"))
            assertEquals(2000L, firstRepo.getLastClearedBeforeMs())

            // Older clear timestamp never rolls back watermark
            assertEquals(0, firstRepo.applyClearUnpinned(1500L, "phone-1"))
            assertEquals(2000L, firstRepo.getLastClearedBeforeMs())

            val remaining = firstRepo.search("", HistoryFilter.ALL)
            assertEquals(2, remaining.size)
            assertTrue(remaining.any { it.id == "p-eq" })
            assertTrue(remaining.any { it.id == "u-new" })
            firstDb.close()

            val reopenedDb = Room.databaseBuilder(context, HistoryDatabase::class.java, dbFile.absolutePath)
                .allowMainThreadQueries()
                .build()
            val reopenedRepo = HistoryRepository(reopenedDb)
            try {
                assertEquals(2000L, reopenedRepo.getLastClearedBeforeMs())

                val skippedAtBoundary = reopenedRepo.upsertItem(makeItem("offline-eq", "phone-1", 2L, text = "resurrect?", createdAtMs = 2000L))
                assertFalse(skippedAtBoundary.inserted)
                assertFalse(skippedAtBoundary.deduplicated)
                assertTrue(skippedAtBoundary.skippedByWatermark)
                assertNull(skippedAtBoundary.item)

                val skippedBelow = reopenedRepo.upsertItem(makeItem("offline-old", "phone-1", 3L, text = "old?", createdAtMs = 1500L))
                assertTrue(skippedBelow.skippedByWatermark)

                val pinnedOld = reopenedRepo.upsertItem(makeItem("offline-pinned", "phone-1", 4L, text = "keep pinned", createdAtMs = 1500L, isPinned = true))
                assertTrue(pinnedOld.inserted)
                assertFalse(pinnedOld.skippedByWatermark)

                val tombstoneOld = reopenedRepo.upsertItem(
                    makeItem("offline-tomb", "phone-1", 5L, text = "deleted item", createdAtMs = 1500L, isDeleted = true, deletedAtMs = 1800L, updatedAtMs = 1800L)
                )
                assertTrue(tombstoneOld.inserted)
                assertFalse(tombstoneOld.skippedByWatermark)
            } finally {
                reopenedDb.close()
            }
        } finally {
            dbFile.delete()
        }
    }

    @Test
    fun upsertItemRefusesOtpContentType() {
        val otpItem = makeItem("otp-1", "laptop-1", 1L, ContentType.OTP, "482910", 1000L)
        try {
            repo.upsertItem(otpItem)
            fail("Expected IllegalArgumentException for OTP item")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        assertTrue(repo.search("", HistoryFilter.ALL).isEmpty())
    }

    @Test
    fun pruneRetentionRemovesExcessAndExpiredNonPinnedWhileKeepingAllPinned() {
        val dayMs = 86_400_000L
        val nowMs = 200L * dayMs

        for (i in 1..3) {
            assertTrue(repo.upsertItem(makeItem("pin-$i", "laptop-1", i.toLong(), text = "pinned-$i", createdAtMs = i * 1000L, isPinned = true)).inserted)
        }
        assertTrue(repo.upsertItem(makeItem("exp-1", "laptop-1", 10L, text = "expired-1", createdAtMs = nowMs - (91L * dayMs))).inserted)
        assertTrue(repo.upsertItem(makeItem("exp-2", "laptop-1", 11L, text = "expired-2", createdAtMs = nowMs - (95L * dayMs))).inserted)

        for (i in 1..1005) {
            val ts = nowMs - (10L * dayMs) + i
            assertTrue(repo.upsertItem(makeItem("rec-$i", "laptop-1", 100L + i, text = "recent-$i", createdAtMs = ts)).inserted)
        }

        val pruned = repo.pruneRetention(nowMs, maxNonPinned = 1000, maxAgeDays = 90L)
        assertEquals(7, pruned)

        val all = repo.search("", HistoryFilter.ALL, limit = 2000)
        assertEquals(1003, all.size)
        assertEquals(3, repo.search("", HistoryFilter.PINNED, limit = 100).size)
        val ids = all.map { it.id }.toSet()
        assertFalse(ids.contains("exp-1"))
        assertFalse(ids.contains("exp-2"))
        assertFalse(ids.contains("rec-1"))
        assertFalse(ids.contains("rec-5"))
        assertTrue(ids.contains("rec-6"))
    }

    @Test
    fun pruneRetentionAgePruningWorksIndependentlyOfCountLimitAndAvoidsOverflow() {
        val dayMs = 86_400_000L
        val nowMs = 200L * dayMs

        assertTrue(repo.upsertItem(makeItem("pin-old", "laptop-1", 1L, text = "pinned old", createdAtMs = nowMs - (120L * dayMs), isPinned = true)).inserted)
        assertTrue(repo.upsertItem(makeItem("exp-1", "laptop-1", 2L, text = "expired-1", createdAtMs = nowMs - (91L * dayMs))).inserted)
        assertTrue(repo.upsertItem(makeItem("exp-2", "laptop-1", 3L, text = "expired-2", createdAtMs = nowMs - (95L * dayMs))).inserted)
        assertTrue(repo.upsertItem(makeItem("rec-1", "laptop-1", 4L, text = "recent-1", createdAtMs = nowMs - (89L * dayMs))).inserted)
        assertTrue(repo.upsertItem(makeItem("rec-2", "laptop-1", 5L, text = "recent-2", createdAtMs = nowMs - (10L * dayMs))).inserted)
        assertTrue(repo.upsertItem(makeItem("rec-3", "laptop-1", 6L, text = "recent-3", createdAtMs = nowMs)).inserted)

        val pruned = repo.pruneRetention(nowMs, maxNonPinned = 1000, maxAgeDays = 90L)
        assertEquals(2, pruned)

        val remainingIds = repo.search("", HistoryFilter.ALL, limit = 100).map { it.id }.toSet()
        assertEquals(setOf("pin-old", "rec-1", "rec-2", "rec-3"), remainingIds)

        // Overflow safety: extreme nowMs or maxAgeDays must not throw or wrongly delete recent items.
        assertEquals(0, repo.pruneRetention(nowMs = Long.MIN_VALUE, maxNonPinned = 1000, maxAgeDays = 90L))
        assertEquals(0, repo.pruneRetention(nowMs = nowMs, maxNonPinned = 1000, maxAgeDays = Long.MAX_VALUE))
        assertEquals(4, repo.search("", HistoryFilter.ALL, limit = 100).size)
    }

    @Test
    fun searchAppliesFiltersAndCaseInsensitiveLiteralSubstringMatching() {
        repo.upsertItem(makeItem("t1", "laptop-1", 1L, ContentType.TEXT, "Save 100% on snacks", createdAtMs = 1000L))
        repo.upsertItem(makeItem("u1", "phone-1", 1L, ContentType.URL, "https://Example.COM/path_1", createdAtMs = 2000L))
        repo.upsertItem(makeItem("p1", "laptop-1", 2L, ContentType.TEXT, "Secret Key", createdAtMs = 3000L, isPinned = true))
        repo.upsertItem(makeItem("d1", "laptop-1", 3L, ContentType.TEXT, "Deleted Secret", createdAtMs = 4000L, isDeleted = true, deletedAtMs = 4100L, updatedAtMs = 4100L))

        val all = repo.search("", HistoryFilter.ALL)
        assertEquals(listOf("p1", "u1", "t1"), all.map { it.id })

        assertEquals(listOf("u1"), repo.search("", HistoryFilter.LINKS).map { it.id })
        assertEquals(listOf("p1"), repo.search("", HistoryFilter.PINNED).map { it.id })

        assertEquals(listOf("t1"), repo.search("100%", HistoryFilter.ALL).map { it.id })
        assertEquals(listOf("u1"), repo.search("example.com/path_1", HistoryFilter.LINKS).map { it.id })
        assertEquals(listOf("p1"), repo.search("secret", HistoryFilter.ALL).map { it.id })
        assertEquals("p1", repo.getLatestItem()?.id)
    }

    @Test
    fun syncStateAndMutationsTrackAckedSeqPinDeleteMissedAndModifiedItems() {
        assertEquals(0L, repo.getLastAckedSeq("phone-1"))
        repo.advanceAckedSeq("phone-1", 5L)
        assertEquals(5L, repo.getLastAckedSeq("phone-1"))
        repo.advanceAckedSeq("phone-1", 3L)
        assertEquals(5L, repo.getLastAckedSeq("phone-1"))

        repo.upsertItem(makeItem("l1", "laptop-1", 1L, text = "one", createdAtMs = 1000L, updatedAtMs = 1000L))
        repo.upsertItem(makeItem("l2", "laptop-1", 2L, text = "two", createdAtMs = 2000L, updatedAtMs = 2000L))
        repo.upsertItem(makeItem("l3", "laptop-1", 3L, text = "three", createdAtMs = 3000L, updatedAtMs = 3000L))
        repo.upsertItem(makeItem("p1", "phone-1", 1L, text = "phone", createdAtMs = 3500L, updatedAtMs = 3500L))

        assertTrue(repo.setPinned("l1", true, updatedAtMs = 5000L))
        assertTrue(repo.deleteItem("l2", deletedAtMs = 6000L))
        assertFalse(repo.deleteItem("l2", deletedAtMs = 6500L))
        assertFalse(repo.deleteItem("missing", deletedAtMs = 6500L))
        assertFalse(repo.setPinned("l2", true, updatedAtMs = 7000L))

        val missed = repo.getMissedItemsSince("laptop-1", afterSeq = 1L)
        assertEquals(2, missed.size)
        assertEquals("l2", missed[0].id)
        assertTrue(missed[0].isDeleted)
        assertEquals(6000L, missed[0].deletedAtMs)
        assertEquals("l3", missed[1].id)
        assertFalse(missed[1].isDeleted)

        val modified = repo.getModifiedItemsSince("laptop-1", afterUpdatedMs = 2500L)
        assertEquals(3, modified.size)
        assertEquals("l3", modified[0].id)
        assertEquals("l1", modified[1].id)
        assertTrue(modified[1].isPinned)
        assertEquals("l2", modified[2].id)
        assertTrue(modified[2].isDeleted)
        assertEquals(6000L, modified[2].deletedAtMs)

        assertFalse(repo.setPinned("l1", false, updatedAtMs = 4999L))
        assertTrue(repo.setPinned("l1", false, updatedAtMs = 7000L))
        assertTrue(repo.search("", HistoryFilter.PINNED).isEmpty())
    }

    @Test
    fun databaseCreatesExpectedIndexes() {
        val cursor = db.openHelper.readableDatabase.query(
            "SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'items'"
        )
        val indexNames = mutableSetOf<String>()
        cursor.use {
            while (it.moveToNext()) {
                indexNames.add(it.getString(0))
            }
        }
        assertTrue(indexNames.contains("ix_items_origin_seq"))
        assertTrue(indexNames.contains("ix_items_deleted_pinned_created"))
        assertTrue(indexNames.contains("ix_items_origin_updated"))
    }

    @Test
    fun securePrefsPersistsPairingPayloadAndFlagsWithCipher() {
        val base64Cipher = object : ValueCipher {
            override fun encrypt(plaintext: String): String =
                Base64.getEncoder().encodeToString(plaintext.toByteArray(Charsets.UTF_8))

            override fun decrypt(ciphertext: String): String =
                String(Base64.getDecoder().decode(ciphertext), Charsets.UTF_8)
        }
        val prefs = SecurePrefs(context, cipher = base64Cipher, prefsName = "test_secure_prefs")
        assertNull(prefs.getPairingPayload())
        assertFalse(prefs.isPaused)
        assertFalse(prefs.isOnboardingDone)

        val payload = PairingPayload(
            v = 1,
            host = "100.64.0.10",
            port = 47651,
            laptopDeviceId = "laptop-uuid",
            pairingSecret = PairingAuth.generateSecretBase64()
        )
        prefs.setPairingPayload(payload)
        prefs.setPhoneDeviceId("phone-uuid")
        prefs.isPaused = true
        prefs.isOnboardingDone = true

        assertEquals(payload, prefs.getPairingPayload())
        assertEquals("phone-uuid", prefs.getPhoneDeviceId())
        assertTrue(prefs.isPaused)
        assertTrue(prefs.isOnboardingDone)

        // Raw SharedPreferences must not contain plaintext pairing_secret.
        val rawStored = context.getSharedPreferences("test_secure_prefs", Context.MODE_PRIVATE)
            .getString("pairing_payload", null)
        assertNotNull(rawStored)
        assertFalse(rawStored!!.contains(payload.pairingSecret))

        prefs.setPairingPayload(null)
        assertNull(prefs.getPairingPayload())
    }
}
