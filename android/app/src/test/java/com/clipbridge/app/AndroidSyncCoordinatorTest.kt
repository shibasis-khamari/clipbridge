package com.clipbridge.app

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.clipbridge.app.core.ClipItem
import com.clipbridge.app.core.ConnectionStatus
import com.clipbridge.app.core.ContentType
import com.clipbridge.app.core.EchoSuppressor
import com.clipbridge.app.core.HistoryFilter
import com.clipbridge.app.core.PairingAuth
import com.clipbridge.app.core.ProtocolConstants
import com.clipbridge.app.core.ProtocolViolationException
import com.clipbridge.app.core.SyncMessage
import com.clipbridge.app.core.SyncProtocol
import com.clipbridge.app.core.TextClassifier
import com.clipbridge.app.core.WireHistoryItem
import com.clipbridge.app.data.HistoryDatabase
import com.clipbridge.app.data.HistoryRepository
import com.clipbridge.app.data.LocalMediaStore
import com.clipbridge.app.service.AndroidSyncCoordinator
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidSyncCoordinatorTest {
    private lateinit var db: HistoryDatabase
    private lateinit var repo: HistoryRepository
    private lateinit var secret: String
    private var nowMs: Long = 1_735_000_000_000L

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, HistoryDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = HistoryRepository(db)
        secret = PairingAuth.generateSecretBase64()
        nowMs = 1_735_000_000_000L
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun handshakeSendsValidHmacHelloWithCursorsAndTransitionsToConnected() {
        val sent = mutableListOf<String>()
        val sender: (String) -> Boolean = { sent.add(it); true }
        val statuses = mutableListOf<Pair<ConnectionStatus, String>>()

        repo.advanceAckedSeq("laptop-1", 42L)
        repo.applyClearUnpinned(1_734_999_000_000L, "phone-1")

        val coordinator = createCoordinator(onStatusChanged = { s, d -> statuses.add(s to d) })
        coordinator.onSessionOpened(sender)

        val nonce = PairingAuth.generateNonceBase64()
        coordinator.handleIncomingMessage(
            SyncProtocol.encode(SyncMessage.Challenge(nonce = nonce, serverTimeMs = nowMs)),
            sender
        )

        assertEquals(1, sent.size)
        val hello = SyncProtocol.decode(sent[0]) as SyncMessage.Hello
        assertEquals("phone-1", hello.deviceId)
        assertEquals(nonce, hello.nonce)
        assertEquals(42L, hello.lastSeenSeqByPeer["laptop-1"])
        assertEquals(1_734_999_000_000L, hello.lastClearedBeforeMs)
        assertTrue(
            PairingAuth.verifyHmacConstantTime(
                secretBase64 = secret,
                deviceId = hello.deviceId,
                timestampMs = hello.timestampMs,
                nonceBase64 = nonce,
                proofHex = hello.authProof,
                nowMs = nowMs
            )
        )
        assertFalse(coordinator.isAuthenticated)

        coordinator.handleIncomingMessage(
            SyncProtocol.encode(
                SyncMessage.HelloAck(
                    deviceId = "laptop-1",
                    serverTimeMs = nowMs + 10L,
                    lastSeenSeqByPeer = mapOf("phone-1" to 0L),
                    lastClearedBeforeMs = 1_734_999_000_000L
                )
            ),
            sender
        )

        assertTrue(coordinator.isAuthenticated)
        assertEquals(ConnectionStatus.Connected to AndroidSyncCoordinator.DETAIL_CONNECTED, statuses.last())
    }

    @Test
    fun inboundValidationRejectsNegativeCursorsNonPositiveSeqAndOversizedText() {
        val sent = mutableListOf<String>()
        val sender: (String) -> Boolean = { sent.add(it); true }
        val coordinator = createCoordinator()
        coordinator.onSessionOpened(sender)
        coordinator.handleIncomingMessage(
            SyncProtocol.encode(SyncMessage.Challenge(PairingAuth.generateNonceBase64(), nowMs)),
            sender
        )

        // Negative last_seen_seq_by_peer in hello_ack -> 4004
        assertProtocolError(ProtocolConstants.CLOSE_MALFORMED) {
            coordinator.handleIncomingMessage(
                SyncProtocol.encode(
                    SyncMessage.HelloAck(
                        deviceId = "laptop-1",
                        serverTimeMs = nowMs,
                        lastSeenSeqByPeer = mapOf("phone-1" to -1L)
                    )
                ),
                sender
            )
        }

        // Complete handshake cleanly
        completeHandshake(coordinator, sender)

        // Persisted clip_push with seq <= 0 -> 4004
        assertProtocolError(ProtocolConstants.CLOSE_MALFORMED) {
            coordinator.handleIncomingMessage(
                SyncProtocol.encode(
                    SyncMessage.ClipPush(
                        id = "bad-seq",
                        seq = 0L,
                        originDeviceId = "laptop-1",
                        contentType = "text",
                        persistInHistory = true,
                        text = "hello",
                        contentHash = TextClassifier.computeHash("hello"),
                        createdAtMs = nowMs
                    )
                ),
                sender
            )
        }

        // history_batch item with seq <= 0 -> 4004
        assertProtocolError(ProtocolConstants.CLOSE_MALFORMED) {
            coordinator.handleIncomingMessage(
                SyncProtocol.encode(
                    SyncMessage.HistoryBatch(
                        listOf(
                            WireHistoryItem(
                                id = "hb-bad",
                                originDeviceId = "laptop-1",
                                seq = 0L,
                                contentType = "text",
                                text = "hi",
                                contentHash = TextClassifier.computeHash("hi"),
                                createdAtMs = nowMs,
                                isPinned = false
                            )
                        )
                    )
                ),
                sender
            )
        }

        // Oversized UTF-8 text -> 4003
        val oversized = "a".repeat(TextClassifier.MAX_BYTES + 1)
        assertProtocolError(ProtocolConstants.CLOSE_OVERSIZED) {
            coordinator.handleIncomingMessage(
                SyncProtocol.encode(
                    SyncMessage.ClipPush(
                        id = "too-big",
                        seq = 1L,
                        originDeviceId = "laptop-1",
                        contentType = "text",
                        persistInHistory = true,
                        text = oversized,
                        contentHash = "ignored",
                        createdAtMs = nowMs
                    )
                ),
                sender
            )
        }

        // Unknown future content_type ("future_type") safely ignored without throwing or acking.
        val beforeCount = sent.size
        coordinator.handleIncomingMessage(
            SyncProtocol.encode(
                SyncMessage.ClipPush(
                    id = "future-1",
                    seq = 99L,
                    originDeviceId = "laptop-1",
                    contentType = "future_type",
                    persistInHistory = true,
                    text = "",
                    contentHash = "abc",
                    createdAtMs = nowMs
                )
            ),
            sender
        )
        assertEquals(beforeCount, sent.size)
        assertEquals(0, repo.search("", HistoryFilter.ALL).size)
    }

    @Test
    fun liveOtpNeverPersistsNeverAcksAndWritesClipboardUnlessPaused() {
        val sent = mutableListOf<String>()
        val sender: (String) -> Boolean = { sent.add(it); true }
        val applied = mutableListOf<Pair<String, String>>()
        val coordinator = createCoordinator(onRemoteClipboardApply = { t, h -> applied.add(t to h) })
        completeHandshake(coordinator, sender)
        sent.clear()

        val otpText = "482 910\r\n"
        val normalized = TextClassifier.normalizeNewlines(otpText)
        val expectedHash = TextClassifier.computeHash(normalized)
        coordinator.handleIncomingMessage(
            SyncProtocol.encode(
                SyncMessage.ClipPush(
                    id = "otp-1",
                    seq = null,
                    originDeviceId = "laptop-1",
                    contentType = "otp",
                    persistInHistory = false,
                    text = otpText,
                    contentHash = "wrong-hash-must-recompute",
                    createdAtMs = nowMs
                )
            ),
            sender
        )

        assertEquals(listOf(normalized to expectedHash), applied)
        assertTrue(sent.isEmpty())
        assertTrue(repo.search("", HistoryFilter.ALL).isEmpty())
        assertEquals(0L, repo.getLastAckedSeq("laptop-1"))

        // While paused, inbound OTP still does not write clipboard or persist.
        coordinator.setPaused(true)
        coordinator.handleIncomingMessage(
            SyncProtocol.encode(
                SyncMessage.ClipPush(
                    id = "otp-2",
                    seq = null,
                    originDeviceId = "laptop-1",
                    contentType = "otp",
                    persistInHistory = false,
                    text = "991122",
                    contentHash = TextClassifier.computeHash("991122"),
                    createdAtMs = nowMs + 10L
                )
            ),
            sender
        )
        assertEquals(1, applied.size)
        assertTrue(sent.isEmpty())
        assertTrue(repo.search("", HistoryFilter.ALL).isEmpty())
    }

    @Test
    fun liveClipPushAppliesBeforeAckAndSkipsClipboardOnExactReplay() {
        val events = mutableListOf<String>()
        val sent = mutableListOf<String>()
        val sender: (String) -> Boolean = { json ->
            events.add("send:${SyncProtocol.decode(json)::class.simpleName}")
            sent.add(json)
            true
        }
        val applied = mutableListOf<String>()
        val coordinator = createCoordinator(
            onRemoteClipboardApply = { text, _ ->
                events.add("apply:$text")
                applied.add(text)
            }
        )
        completeHandshake(coordinator, sender)
        events.clear()
        sent.clear()

        val raw = "line1\r\nline2"
        val normalized = "line1\nline2"
        val push = SyncProtocol.encode(
            SyncMessage.ClipPush(
                id = "clip-1",
                seq = 1L,
                originDeviceId = "laptop-1",
                contentType = "text",
                persistInHistory = true,
                text = raw,
                contentHash = "untrusted-hash",
                createdAtMs = nowMs
            )
        )

        coordinator.handleIncomingMessage(push, sender)
        assertEquals(listOf("apply:$normalized", "send:Ack"), events)
        assertEquals(TextClassifier.computeHash(normalized), repo.getLatestItem()?.contentHash)
        assertEquals(1L, repo.getLastAckedSeq("laptop-1"))

        // Exact replay -> sends ack again, does NOT re-apply clipboard!
        events.clear()
        coordinator.handleIncomingMessage(push, sender)
        assertEquals(listOf("send:Ack"), events)
        assertEquals(1, applied.size)

        // Brand-new id/seq with same top text -> dedups timestamp and DOES apply clipboard.
        events.clear()
        coordinator.handleIncomingMessage(
            SyncProtocol.encode(
                SyncMessage.ClipPush(
                    id = "clip-2",
                    seq = 2L,
                    originDeviceId = "laptop-1",
                    contentType = "text",
                    persistInHistory = true,
                    text = normalized,
                    contentHash = TextClassifier.computeHash(normalized),
                    createdAtMs = nowMs + 500L
                )
            ),
            sender
        )
        assertEquals(listOf("apply:$normalized", "send:Ack"), events)
        assertEquals(2L, repo.getLastAckedSeq("laptop-1"))
    }

    @Test
    fun historyBatchMergesHistoryOnlySkipsOtpAndAcksHighestSeqPerOrigin() {
        val sent = mutableListOf<String>()
        val sender: (String) -> Boolean = { sent.add(it); true }
        val applied = mutableListOf<String>()
        val coordinator = createCoordinator(onRemoteClipboardApply = { text, _ -> applied.add(text) })
        completeHandshake(coordinator, sender)
        sent.clear()

        coordinator.handleIncomingMessage(
            SyncProtocol.encode(
                SyncMessage.HistoryBatch(
                    listOf(
                        WireHistoryItem(
                            id = "h-1",
                            originDeviceId = "laptop-1",
                            seq = 3L,
                            contentType = "url",
                            text = "https://example.com/a\r\n",
                            contentHash = "ignored",
                            createdAtMs = nowMs,
                            isPinned = true
                        ),
                        WireHistoryItem(
                            id = "h-otp",
                            originDeviceId = "laptop-1",
                            seq = 4L,
                            contentType = "otp",
                            text = "123456",
                            contentHash = "ignored",
                            createdAtMs = nowMs + 1L,
                            isPinned = false
                        ),
                        WireHistoryItem(
                            id = "h-2",
                            originDeviceId = "laptop-1",
                            seq = 5L,
                            contentType = "text",
                            text = "hello",
                            contentHash = "ignored",
                            createdAtMs = nowMs + 2L,
                            isPinned = false
                        )
                    )
                )
            ),
            sender
        )

        assertTrue("history_batch must NEVER overwrite OS clipboard", applied.isEmpty())
        assertEquals(2, repo.search("", HistoryFilter.ALL).size)
        assertEquals(5L, repo.getLastAckedSeq("laptop-1"))
        assertEquals(1, sent.size)
        val ack = SyncProtocol.decode(sent[0]) as SyncMessage.Ack
        assertEquals("h-2", ack.id)
        assertEquals("laptop-1", ack.originDeviceId)
        assertEquals(5L, ack.seq)
    }

    @Test
    fun localCaptureEnforcesPauseOtpNonPersistenceTooLargeAndForcePush() {
        val sent = mutableListOf<String>()
        val sender: (String) -> Boolean = { sent.add(it); true }
        val notices = mutableListOf<String>()
        val echo = EchoSuppressor(clockMs = { nowMs })
        val coordinator = createCoordinator(echoSuppressor = echo, onTooLargeSkipped = { notices.add(it) })
        completeHandshake(coordinator, sender)
        sent.clear()

        // Local OTP -> live clip_push with explicit "seq": null, never persisted
        coordinator.handleLocalClipboardText("123-456")
        assertEquals(1, sent.size)
        assertTrue(sent[0].contains("\"seq\":null"))
        assertTrue(sent[0].contains("\"persist_in_history\":false"))
        assertTrue(repo.search("", HistoryFilter.ALL).isEmpty())
        sent.clear()

        // Too large -> notice raised, nothing sent or persisted
        coordinator.handleLocalClipboardText("x".repeat(TextClassifier.MAX_BYTES + 1))
        assertEquals(1, notices.size)
        assertTrue(sent.isEmpty())

        // Echo suppression blocks matching remote hash unless forcePushFromHistory = true
        val text = "https://clipbridge.local"
        val hash = TextClassifier.computeHash(text)
        echo.recordRemoteWrite(hash)
        coordinator.handleLocalClipboardText(text, forcePushFromHistory = false)
        assertTrue(sent.isEmpty())
        coordinator.handleLocalClipboardText(text, forcePushFromHistory = true)
        assertEquals(1, sent.size)
        val pushed = SyncProtocol.decode(sent[0]) as SyncMessage.ClipPush
        assertEquals("url", pushed.contentType)
        assertTrue(pushed.persistInHistory)
        assertEquals(1, repo.search("", HistoryFilter.ALL).size)
        sent.clear()

        // Pause stops outgoing capture AND incoming live writes while still persisting incoming history
        coordinator.setPaused(true)
        coordinator.handleLocalClipboardText("should not send")
        assertTrue(sent.isEmpty())
        coordinator.handleIncomingMessage(
            SyncProtocol.encode(
                SyncMessage.ClipPush(
                    id = "while-paused",
                    seq = 10L,
                    originDeviceId = "laptop-1",
                    contentType = "text",
                    persistInHistory = true,
                    text = "saved while paused",
                    contentHash = TextClassifier.computeHash("saved while paused"),
                    createdAtMs = nowMs + 100L
                )
            ),
            sender
        )
        assertEquals(2, repo.search("", HistoryFilter.ALL).size)
        assertEquals(1, sent.size)
        assertTrue(SyncProtocol.decode(sent[0]) is SyncMessage.Ack)
    }

    @Test
    fun sentMetadataCursorTracksExactSameMsAndFailsClosedWhenSendReturnsFalse() {
        val item1 = ClipItem(
            id = "m-1",
            originDeviceId = "laptop-1",
            seq = 1L,
            contentType = ContentType.TEXT,
            text = "one",
            contentHash = TextClassifier.computeHash("one"),
            createdAtMs = 1_000L,
            isPinned = false,
            isDeleted = false,
            deletedAtMs = null,
            updatedAtMs = 1_000L
        )
        val item2 = ClipItem(
            id = "m-2",
            originDeviceId = "laptop-1",
            seq = 2L,
            contentType = ContentType.TEXT,
            text = "two",
            contentHash = TextClassifier.computeHash("two"),
            createdAtMs = 1_000L,
            isPinned = false,
            isDeleted = false,
            deletedAtMs = null,
            updatedAtMs = 1_000L
        )
        repo.upsertItem(item1)
        repo.upsertItem(item2)
        // Pin item1 while offline at ts = 2_000L
        assertTrue(repo.setPinned("m-1", true, 2_000L))

        val coordinator = createCoordinator()
        val failedSent = mutableListOf<String>()
        val failingSender: (String) -> Boolean = { json ->
            failedSent.add(json)
            // Allow hello, fail catch-up item_pin!
            !json.contains("\"item_pin\"")
        }
        completeHandshake(coordinator, failingSender)
        assertTrue(failedSent.any { it.contains("\"item_pin\"") && it.contains("\"m-1\"") })
        coordinator.onSessionClosed(failingSender, ConnectionStatus.Reconnecting, "Laptop unreachable")

        // Reconnect with working sender -> m-1 MUST be re-sent because previous catch-up failed!
        val okSent = mutableListOf<String>()
        val okSender: (String) -> Boolean = { okSent.add(it); true }
        completeHandshake(coordinator, okSender)
        assertEquals(1, okSent.count { it.contains("\"item_pin\"") && it.contains("\"m-1\"") })

        // Pin item2 at the EXACT same updatedAtMs (2_000L) while disconnected, then reconnect.
        coordinator.onSessionClosed(okSender, ConnectionStatus.Reconnecting, "Laptop unreachable")
        assertTrue(repo.setPinned("m-2", true, 2_000L))

        val thirdSent = mutableListOf<String>()
        val thirdSender: (String) -> Boolean = { thirdSent.add(it); true }
        completeHandshake(coordinator, thirdSender)
        assertEquals(0, thirdSent.count { it.contains("\"item_pin\"") && it.contains("\"m-1\"") })
        assertEquals(1, thirdSent.count { it.contains("\"item_pin\"") && it.contains("\"m-2\"") })

        // Live pinItem with failing sender does NOT advance cursor.
        coordinator.onSessionClosed(thirdSender, ConnectionStatus.Reconnecting, "Laptop unreachable")
        assertTrue(repo.setPinned("m-1", false, 3_000L))
        val fourthSent = mutableListOf<String>()
        val fourthSender: (String) -> Boolean = { fourthSent.add(it); true }
        completeHandshake(coordinator, fourthSender)
        assertEquals(1, fourthSent.count { it.contains("\"item_pin\"") && it.contains("\"m-1\"") })
        assertNull(repo.getByIdSafe("nonexistent"))
    }

    @Test
    fun catchUpChunksLargeHistoryBatchAndPropagatesClearWatermark() {
        repo.applyClearUnpinned(1_000L, "phone-1")
        for (i in 1..55) {
            val seq = repo.allocateNextSeq("phone-1")
            val text = "item-$i"
            repo.upsertItem(
                ClipItem(
                    id = "p-$i",
                    originDeviceId = "phone-1",
                    seq = seq,
                    contentType = ContentType.TEXT,
                    text = text,
                    contentHash = TextClassifier.computeHash(text),
                    createdAtMs = 2_000L + i,
                    isPinned = false,
                    isDeleted = false,
                    deletedAtMs = null,
                    updatedAtMs = 2_000L + i
                )
            )
        }

        val sent = mutableListOf<String>()
        val sender: (String) -> Boolean = { sent.add(it); true }
        val coordinator = createCoordinator()
        completeHandshake(coordinator, sender, peerClearedBeforeMs = 0L, peerLastAckedSeq = 0L)

        val decoded = sent.map { SyncProtocol.decode(it) }
        assertTrue(decoded.any { it is SyncMessage.ClearUnpinned && it.clearedBeforeMs == 1_000L })
        val batches = decoded.filterIsInstance<SyncMessage.HistoryBatch>()
        assertEquals(2, batches.size)
        assertEquals(50, batches[0].items.size)
        assertEquals(5, batches[1].items.size)
    }

    @Test
    fun detachedCoordinatorIgnoresEventsAndNeverFiresCallbacks() {
        val sent = mutableListOf<String>()
        val sender: (String) -> Boolean = { sent.add(it); true }
        val applied = mutableListOf<String>()
        val statuses = mutableListOf<Pair<ConnectionStatus, String>>()
        val notices = mutableListOf<String>()

        val coordinator = createCoordinator(
            onRemoteClipboardApply = { text, _ -> applied.add(text) },
            onTooLargeSkipped = { notices.add(it) },
            onStatusChanged = { s, d -> statuses.add(s to d) }
        )
        completeHandshake(coordinator, sender)
        sent.clear()
        applied.clear()
        statuses.clear()
        notices.clear()

        coordinator.detach()
        assertTrue(coordinator.isDetached)
        assertFalse(coordinator.isAuthenticated)

        coordinator.setConnectionStatus(ConnectionStatus.TailscaleOff, "Tailscale off")
        coordinator.setPaused(true)
        coordinator.onSessionClosed(sender, ConnectionStatus.Reconnecting, "Laptop unreachable")
        coordinator.handleLocalClipboardText("x".repeat(TextClassifier.MAX_BYTES + 1))
        coordinator.handleLocalClipboardText("should not send")
        coordinator.handleIncomingMessage(
            SyncProtocol.encode(
                SyncMessage.ClipPush(
                    id = "after-detach",
                    seq = 7L,
                    originDeviceId = "laptop-1",
                    contentType = "text",
                    persistInHistory = true,
                    text = "stale clip",
                    contentHash = TextClassifier.computeHash("stale clip"),
                    createdAtMs = nowMs + 100L
                )
            ),
            sender
        )

        assertTrue(sent.isEmpty())
        assertTrue(applied.isEmpty())
        assertTrue(statuses.isEmpty())
        assertTrue(notices.isEmpty())
        assertTrue(repo.search("", HistoryFilter.ALL).isEmpty())
    }

    @Test
    fun imageClipPushInboundReplayIdempotencyAndHistoryBatchLazyFetch() {
        val sent = mutableListOf<String>()
        val sender: (String) -> Boolean = { sent.add(it); true }
        val remoteImages = mutableListOf<Pair<String, Boolean>>()
        val lazyImages = mutableListOf<String>()

        val coordinator = AndroidSyncCoordinator(
            localDeviceId = "phone-1",
            deviceName = "Test Phone",
            expectedPeerDeviceId = "laptop-1",
            pairingSecretBase64 = secret,
            historyRepository = repo,
            echoSuppressor = EchoSuppressor(clockMs = { nowMs }),
            clockMs = { nowMs },
            onRemoteImageReceived = { item, shouldWrite, onReadyToAck ->
                remoteImages.add(item.id to shouldWrite)
                onReadyToAck()
            },
            onHistoryBatchImageReceived = { item ->
                lazyImages.add(item.id)
            }
        )
        completeHandshake(coordinator, sender)
        sent.clear()

        val mediaId = "550e8400-e29b-41d4-a716-446655440000"
        val hash1 = "a".repeat(64)
        val push = SyncProtocol.encode(
            SyncMessage.ClipPush(
                id = "img-live-1",
                seq = 1L,
                originDeviceId = "laptop-1",
                contentType = "image",
                persistInHistory = true,
                text = "",
                contentHash = hash1,
                createdAtMs = nowMs,
                mediaId = mediaId,
                mimeType = "image/png",
                byteSize = 1234L,
                width = 800,
                height = 600
            )
        )

        coordinator.handleIncomingMessage(push, sender)
        assertEquals(listOf("img-live-1" to true), remoteImages)
        assertEquals(1, sent.size)
        assertTrue(SyncProtocol.decode(sent[0]) is SyncMessage.Ack)
        assertEquals(1, repo.search("", HistoryFilter.IMAGES).size)

        // Exact replay must NOT re-trigger live clipboard write.
        sent.clear()
        coordinator.handleIncomingMessage(push, sender)
        assertEquals(1, remoteImages.size)
        assertEquals(listOf("img-live-1"), lazyImages)
        assertEquals(1, sent.size)
        assertTrue(SyncProtocol.decode(sent[0]) is SyncMessage.Ack)

        // history_batch image item triggers lazy download only (never clipboard write).
        val mediaId2 = "11111111-2222-3333-4444-555555555555"
        val hash2 = "b".repeat(64)
        coordinator.handleIncomingMessage(
            SyncProtocol.encode(
                SyncMessage.HistoryBatch(
                    listOf(
                        WireHistoryItem(
                            id = "img-hb-1",
                            originDeviceId = "laptop-1",
                            seq = 2L,
                            contentType = "image",
                            text = "",
                            contentHash = hash2,
                            createdAtMs = nowMs + 10L,
                            isPinned = false,
                            mediaId = mediaId2,
                            mimeType = "image/jpeg",
                            byteSize = 5555L,
                            width = 1080,
                            height = 2400
                        )
                    )
                )
            ),
            sender
        )
        assertEquals(1, remoteImages.size)
        assertTrue(lazyImages.contains("img-hb-1"))
        assertEquals(2, repo.search("", HistoryFilter.IMAGES).size)
    }

    @Test
    fun offlineImagePendingUploadWithheldFromHistoryBatchUntilUploadedAndCleared() {
        var uploadResult = false
        var pendingFlushTriggered = 0
        val sent = mutableListOf<String>()
        val sender: (String) -> Boolean = { sent.add(it); true }

        val coordinator = AndroidSyncCoordinator(
            localDeviceId = "phone-1",
            deviceName = "Test Phone",
            expectedPeerDeviceId = "laptop-1",
            pairingSecretBase64 = secret,
            historyRepository = repo,
            echoSuppressor = EchoSuppressor(clockMs = { nowMs }),
            clockMs = { nowMs },
            onMediaUploadRequested = { _, onDone -> onDone(uploadResult) },
            onPendingMediaUploadsAvailable = { pendingFlushTriggered++ }
        )

        val mediaId = "550e8400-e29b-41d4-a716-446655440010"
        val imgHash = "c".repeat(64)

        // While offline: seq=1 text, seq=2 image (upload fails -> stays pending), seq=3 text.
        coordinator.handleLocalClipboardText("before offline image")
        nowMs += 100L
        coordinator.handleLocalImage(
            mediaId = mediaId,
            mimeType = "image/png",
            byteSize = 2048L,
            width = 100,
            height = 200,
            sha256Hex = imgHash
        )
        nowMs += 100L
        coordinator.handleLocalClipboardText("after offline image")

        assertTrue(repo.isMediaPendingUpload(mediaId))
        assertEquals(listOf(mediaId), repo.getPendingUploadMediaIds())

        // Reconnect: hello_ack triggers catch-up -> only seq=1 is emitted; seq=2 & seq=3 are withheld!
        completeHandshake(coordinator, sender, peerLastAckedSeq = 0L)
        val initialBatches = sent.map { SyncProtocol.decode(it) }.filterIsInstance<SyncMessage.HistoryBatch>()
        val initialIds = initialBatches.flatMap { it.items }.map { it.seq }
        assertEquals(listOf(1L), initialIds)
        assertEquals(1, pendingFlushTriggered)

        // Simulate HTTP PUT /media/{id} returning 200 OK on reconnect flush.
        sent.clear()
        coordinator.onMediaUploadCompleted(mediaId)
        assertFalse(repo.isMediaPendingUpload(mediaId))
        assertTrue(coordinator.resumeCatchUpAfterPendingUpload())

        val resumedBatches = sent.map { SyncProtocol.decode(it) }.filterIsInstance<SyncMessage.HistoryBatch>()
        val resumedSeqs = resumedBatches.flatMap { it.items }.map { it.seq }
        assertEquals(listOf(2L, 3L), resumedSeqs)
        assertEquals(mediaId, resumedBatches.flatMap { it.items }.first { it.seq == 2L }.mediaId)

        // Live upload path marks pending and clears it before emitting clip_push.
        sent.clear()
        uploadResult = true
        val liveMediaId = "550e8400-e29b-41d4-a716-446655440011"
        val liveHash = "d".repeat(64)
        nowMs += 100L
        coordinator.handleLocalImage(
            mediaId = liveMediaId,
            mimeType = "image/jpeg",
            byteSize = 4096L,
            width = 300,
            height = 400,
            sha256Hex = liveHash
        )
        assertFalse(repo.isMediaPendingUpload(liveMediaId))
        assertTrue(sent.any { SyncProtocol.decode(it) is SyncMessage.ClipPush })
    }

    @Test
    fun topItemImageDedupKeepsExistingBlobAndDeletesOrphanOrUpdatesPrunedBlob() {
        val mediaDir = Files.createTempDirectory("clipbridge-dedup-test-").toFile()
        try {
            val store = LocalMediaStore(mediaDir, clockMs = { nowMs })
            val mediaRepo = HistoryRepository(db, store)
            val sent = mutableListOf<String>()
            val sender: (String) -> Boolean = { sent.add(it); true }

            val coordinator = AndroidSyncCoordinator(
                localDeviceId = "phone-1",
                deviceName = "Test Phone",
                expectedPeerDeviceId = "laptop-1",
                pairingSecretBase64 = secret,
                historyRepository = mediaRepo,
                echoSuppressor = EchoSuppressor(clockMs = { nowMs }),
                clockMs = { nowMs },
                mediaFileExists = { id -> store.getFile(id) != null },
                deleteLocalMedia = { id -> store.delete(id) }
            )
            completeHandshake(coordinator, sender)
            sent.clear()

            val bytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4)
            val id1 = "10000000-0000-0000-0000-000000000001"
            val hash = store.save(id1, "image/png", bytes).second

            coordinator.handleLocalImage(
                mediaId = id1,
                mimeType = "image/png",
                byteSize = bytes.size.toLong(),
                width = 50,
                height = 50,
                sha256Hex = hash
            )
            assertNotNull(store.getFile(id1))
            val firstRow = mediaRepo.getLatestItem()!!
            assertEquals(id1, firstRow.mediaId)

            // Dedup with existing blob intact: deletes newly staged orphan id2 and keeps id1.
            val id2 = "20000000-0000-0000-0000-000000000002"
            store.save(id2, "image/png", bytes, hash)
            nowMs += 100L
            coordinator.handleLocalImage(
                mediaId = id2,
                mimeType = "image/png",
                byteSize = bytes.size.toLong(),
                width = 50,
                height = 50,
                sha256Hex = hash,
                forcePushFromHistory = true
            )
            assertNotNull(store.getFile(id1))
            assertNull("Orphaned duplicate file id2 must be deleted", store.getFile(id2))
            assertEquals(1, mediaRepo.search("", HistoryFilter.IMAGES).size)
            assertEquals(id1, mediaRepo.getLatestItem()!!.mediaId)
            val lastPush = SyncProtocol.decode(sent.last()) as SyncMessage.ClipPush
            assertEquals(id1, lastPush.mediaId)

            // Simulate old blob id1 pruned from disk while DB row persists; stage id3 and dedup.
            assertTrue(store.delete(id1))
            assertNull(store.getFile(id1))
            val id3 = "30000000-0000-0000-0000-000000000003"
            store.save(id3, "image/jpeg", bytes, hash)
            nowMs += 100L
            coordinator.handleLocalImage(
                mediaId = id3,
                mimeType = "image/jpeg",
                byteSize = bytes.size.toLong(),
                width = 64,
                height = 64,
                sha256Hex = hash,
                forcePushFromHistory = true
            )
            assertNotNull("Newly staged replacement id3 must be kept when id1 was pruned", store.getFile(id3))
            val updatedRow = mediaRepo.getLatestItem()!!
            assertEquals(firstRow.id, updatedRow.id)
            assertEquals(id3, updatedRow.mediaId)
            assertEquals("image/jpeg", updatedRow.mimeType)
            assertEquals(64, updatedRow.width)
            val replacementPush = SyncProtocol.decode(sent.last()) as SyncMessage.ClipPush
            assertEquals(id3, replacementPush.mediaId)
        } finally {
            mediaDir.deleteRecursively()
        }
    }

    @Test
    fun inboundImageValidationRejectsInvalidByteSizeMimeAndContentHashWith4004() {
        val sent = mutableListOf<String>()
        val sender: (String) -> Boolean = { sent.add(it); true }
        val coordinator = createCoordinator()
        completeHandshake(coordinator, sender)

        val validMediaId = "550e8400-e29b-41d4-a716-446655440099"
        val validHash = "0123456789abcdef".repeat(4)

        // clip_push: byteSize <= 0 -> 4004
        assertProtocolError(ProtocolConstants.CLOSE_MALFORMED) {
            coordinator.handleIncomingMessage(
                SyncProtocol.encode(
                    SyncMessage.ClipPush(
                        id = "bad-size-0",
                        seq = 1L,
                        originDeviceId = "laptop-1",
                        contentType = "image",
                        persistInHistory = true,
                        text = "",
                        contentHash = validHash,
                        createdAtMs = nowMs,
                        mediaId = validMediaId,
                        mimeType = "image/png",
                        byteSize = 0L
                    )
                ),
                sender
            )
        }

        // clip_push: bad MIME ("image/jpg" or null or "application/pdf") -> 4004
        for (badMime in listOf(null, "application/pdf", "image/jpg")) {
            assertProtocolError(ProtocolConstants.CLOSE_MALFORMED) {
                coordinator.handleIncomingMessage(
                    SyncProtocol.encode(
                        SyncMessage.ClipPush(
                            id = "bad-mime",
                            seq = 2L,
                            originDeviceId = "laptop-1",
                            contentType = "image",
                            persistInHistory = true,
                            text = "",
                            contentHash = validHash,
                            createdAtMs = nowMs,
                            mediaId = validMediaId,
                            mimeType = badMime,
                            byteSize = 100L
                        )
                    ),
                    sender
                )
            }
        }

        // clip_push: bad contentHash (short, non-hex, uppercase) -> 4004
        for (badHash in listOf("abcdef", "g".repeat(64), "A".repeat(64))) {
            assertProtocolError(ProtocolConstants.CLOSE_MALFORMED) {
                coordinator.handleIncomingMessage(
                    SyncProtocol.encode(
                        SyncMessage.ClipPush(
                            id = "bad-hash",
                            seq = 3L,
                            originDeviceId = "laptop-1",
                            contentType = "image",
                            persistInHistory = true,
                            text = "",
                            contentHash = badHash,
                            createdAtMs = nowMs,
                            mediaId = validMediaId,
                            mimeType = "image/png",
                            byteSize = 100L
                        )
                    ),
                    sender
                )
            }
        }

        // history_batch: byteSize <= 0, bad MIME, bad contentHash -> 4004
        assertProtocolError(ProtocolConstants.CLOSE_MALFORMED) {
            coordinator.handleIncomingMessage(
                SyncProtocol.encode(
                    SyncMessage.HistoryBatch(
                        listOf(
                            WireHistoryItem(
                                id = "hb-bad-size",
                                originDeviceId = "laptop-1",
                                seq = 4L,
                                contentType = "image",
                                text = "",
                                contentHash = validHash,
                                createdAtMs = nowMs,
                                isPinned = false,
                                mediaId = validMediaId,
                                mimeType = "image/png",
                                byteSize = 0L
                            )
                        )
                    )
                ),
                sender
            )
        }
        assertProtocolError(ProtocolConstants.CLOSE_MALFORMED) {
            coordinator.handleIncomingMessage(
                SyncProtocol.encode(
                    SyncMessage.HistoryBatch(
                        listOf(
                            WireHistoryItem(
                                id = "hb-bad-mime",
                                originDeviceId = "laptop-1",
                                seq = 5L,
                                contentType = "image",
                                text = "",
                                contentHash = validHash,
                                createdAtMs = nowMs,
                                isPinned = false,
                                mediaId = validMediaId,
                                mimeType = "image/jpg",
                                byteSize = 100L
                            )
                        )
                    )
                ),
                sender
            )
        }
        assertProtocolError(ProtocolConstants.CLOSE_MALFORMED) {
            coordinator.handleIncomingMessage(
                SyncProtocol.encode(
                    SyncMessage.HistoryBatch(
                        listOf(
                            WireHistoryItem(
                                id = "hb-bad-hash",
                                originDeviceId = "laptop-1",
                                seq = 6L,
                                contentType = "image",
                                text = "",
                                contentHash = "BAD",
                                createdAtMs = nowMs,
                                isPinned = false,
                                mediaId = validMediaId,
                                mimeType = "image/webp",
                                byteSize = 100L
                            )
                        )
                    )
                ),
                sender
            )
        }
    }

    private fun createCoordinator(
        echoSuppressor: EchoSuppressor = EchoSuppressor(clockMs = { nowMs }),
        onRemoteClipboardApply: (String, String) -> Unit = { _, _ -> },
        onTooLargeSkipped: (String) -> Unit = {},
        onStatusChanged: (ConnectionStatus, String) -> Unit = { _, _ -> }
    ) = AndroidSyncCoordinator(
        localDeviceId = "phone-1",
        deviceName = "Test Phone",
        expectedPeerDeviceId = "laptop-1",
        pairingSecretBase64 = secret,
        historyRepository = repo,
        echoSuppressor = echoSuppressor,
        clockMs = { nowMs },
        onRemoteClipboardApply = onRemoteClipboardApply,
        onTooLargeSkipped = onTooLargeSkipped,
        onStatusChanged = onStatusChanged
    )

    private fun completeHandshake(
        coordinator: AndroidSyncCoordinator,
        sender: (String) -> Boolean,
        peerLastAckedSeq: Long = 0L,
        peerClearedBeforeMs: Long = 0L
    ) {
        coordinator.onSessionOpened(sender)
        coordinator.handleIncomingMessage(
            SyncProtocol.encode(SyncMessage.Challenge(PairingAuth.generateNonceBase64(), nowMs)),
            sender
        )
        coordinator.handleIncomingMessage(
            SyncProtocol.encode(
                SyncMessage.HelloAck(
                    deviceId = "laptop-1",
                    serverTimeMs = nowMs + 5L,
                    lastSeenSeqByPeer = mapOf("phone-1" to peerLastAckedSeq),
                    lastClearedBeforeMs = peerClearedBeforeMs
                )
            ),
            sender
        )
    }

    private fun assertProtocolError(expectedCloseCode: Int, block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected ProtocolViolationException($expectedCloseCode)")
        } catch (ex: ProtocolViolationException) {
            assertEquals(expectedCloseCode, ex.closeCode)
        }
    }

    private fun HistoryRepository.getByIdSafe(id: String): ClipItem? =
        search("", HistoryFilter.ALL, limit = 200).firstOrNull { it.id == id }
}
