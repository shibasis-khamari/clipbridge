package com.clipbridge.app.service

import com.clipbridge.app.core.ClipItem
import com.clipbridge.app.core.ConnectionStatus
import com.clipbridge.app.core.ContentType
import com.clipbridge.app.core.DiagnosticLog
import com.clipbridge.app.core.EchoSuppressor
import com.clipbridge.app.core.PairingAuth
import com.clipbridge.app.core.ProtocolConstants
import com.clipbridge.app.core.ProtocolViolationException
import com.clipbridge.app.core.SyncMessage
import com.clipbridge.app.core.SyncProtocol
import com.clipbridge.app.core.TextClassifier
import com.clipbridge.app.core.WireHistoryItem
import com.clipbridge.app.data.HistoryRepository
import com.clipbridge.app.data.LocalMediaStore
import java.util.ArrayDeque
import java.util.UUID

/**
 * Pure JVM-testable clipboard sync state machine mirroring Windows `SyncEngine.cs` parity:
 * - Challenge/HMAC `hello` handshake and `hello_ack` catch-up negotiation
 * - Live `clip_push` persistence, replay idempotency, OTP non-persistence, and apply-before-`ack` ordering
 * - History-only offline `history_batch` merging and exact same-ms `SentMetadataCursor` tracking
 * - Pause semantics (stops outgoing capture/send and incoming OS clipboard writes while still persisting history)
 * - Fail-closed metadata cursor advancement (only marks sent when `sender(json)` returns `true`)
 */
class AndroidSyncCoordinator(
    val localDeviceId: String,
    private val deviceName: String,
    private val expectedPeerDeviceId: String,
    private val pairingSecretBase64: String,
    private val historyRepository: HistoryRepository,
    private val echoSuppressor: EchoSuppressor,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val log: DiagnosticLog = DiagnosticLog(),
    private val onRemoteClipboardApply: (normalizedText: String, hash: String) -> Unit = { _, _ -> },
    private val onRemoteImageReceived: (item: ClipItem, shouldWriteClipboard: Boolean, onReadyToAck: () -> Unit) -> Unit = { _, _, onReady -> onReady() },
    private val onHistoryBatchImageReceived: (item: ClipItem) -> Unit = {},
    private val onMediaUploadRequested: (item: ClipItem, onUploaded: (Boolean) -> Unit) -> Unit = { _, onDone -> onDone(true) },
    private val mediaFileExists: (mediaId: String) -> Boolean = { true },
    private val deleteLocalMedia: (mediaId: String) -> Unit = {},
    private val onPendingMediaUploadsAvailable: () -> Unit = {},
    private val onTooLargeSkipped: (message: String) -> Unit = {},
    private val onStatusChanged: (status: ConnectionStatus, detail: String) -> Unit = { _, _ -> },
    private val onHistoryChanged: () -> Unit = {},
    initialPaused: Boolean = false
) {
    private val stateGate = Any()
    private val recentSeenIds = HashSet<String>()
    private val recentSeenOriginSeqs = HashSet<Pair<String, Long>>()
    private val recentSeenOrder = ArrayDeque<SeenEntry>()
    private val lastSentMetadataByPeer = HashMap<String, SentMetadataCursor>()

    private var connectingSender: ((String) -> Boolean)? = null
    private var activeSender: ((String) -> Boolean)? = null
    private var connectedPeerDeviceId: String? = null
    private var awaitingChallenge: Boolean = false
    private var awaitingHelloAck: Boolean = false
    private var pendingChallengeNonce: String? = null
    private var latestSessionEpoch: Long = 0L
    private var catchUpCompleted: Boolean = false
    private var sessionCatchUpCursorSeq: Long = 0L
    private var isPausedFlag: Boolean = initialPaused
    private var isDetachedFlag: Boolean = false
    private var underlyingStatus: ConnectionStatus = ConnectionStatus.TailscaleOff
    private var underlyingDetail: String = DETAIL_TAILSCALE_OFF

    private data class SeenEntry(val id: String, val originDeviceId: String, val seq: Long)

    private data class MetadataKey(val id: String, val isDeleted: Boolean, val isPinned: Boolean)

    private class SentMetadataCursor {
        var updatedMs: Long = 0L
        val keysAtUpdatedMs = HashSet<MetadataKey>()
    }

    private data class CatchUpEntry(
        val json: String,
        val metadataEntries: List<Pair<MetadataKey, Long>>
    )

    private data class CatchUpPlan(
        val entries: List<CatchUpEntry>,
        val highestProcessedSeq: Long,
        val blockedOnPendingUpload: Boolean
    )

    private data class ValidatedImageFields(
        val mediaId: String,
        val mimeType: String,
        val byteSize: Long,
        val contentHash: String
    )

    val isPaused: Boolean
        get() = synchronized(stateGate) { isPausedFlag }

    val isAuthenticated: Boolean
        get() = synchronized(stateGate) { !isDetachedFlag && activeSender != null }

    val isDetached: Boolean
        get() = synchronized(stateGate) { isDetachedFlag }

    /**
     * Permanently detaches this coordinator (e.g., after re-pairing), preventing any further
     * callbacks, outbound sends, or inbound frame handling from stale draining sessions.
     */
    fun detach() {
        synchronized(stateGate) {
            isDetachedFlag = true
            connectingSender = null
            activeSender = null
            connectedPeerDeviceId = null
            awaitingChallenge = false
            awaitingHelloAck = false
            pendingChallengeNonce = null
            catchUpCompleted = false
            sessionCatchUpCursorSeq = 0L
            latestSessionEpoch++
        }
    }

    /**
     * Updates pause state, emitting `Paused` when paused or restoring the underlying transport
     * status when resumed.
     */
    fun setPaused(paused: Boolean) {
        val emit: Pair<ConnectionStatus, String>? = synchronized(stateGate) {
            if (isDetachedFlag || isPausedFlag == paused) {
                null
            } else {
                isPausedFlag = paused
                if (paused) {
                    ConnectionStatus.Paused to DETAIL_PAUSED
                } else {
                    underlyingStatus to underlyingDetail
                }
            }
        }
        if (emit != null && !isDetached) {
            log.info(if (paused) "Sync paused by user." else "Sync resumed by user.")
            onStatusChanged(emit.first, emit.second)
        }
    }

    /**
     * Updates the underlying transport status and notifies listeners unless currently paused.
     */
    fun setConnectionStatus(status: ConnectionStatus, detail: String) {
        val shouldEmit: Boolean
        synchronized(stateGate) {
            if (isDetachedFlag) {
                shouldEmit = false
            } else if (status == ConnectionStatus.Paused) {
                isPausedFlag = true
                shouldEmit = true
            } else {
                underlyingStatus = status
                underlyingDetail = detail
                shouldEmit = !isPausedFlag
            }
        }
        if (shouldEmit && !isDetached) {
            onStatusChanged(status, detail)
        }
    }

    /**
     * Marks a new WebSocket connection as opened and awaiting a server `challenge`.
     */
    fun onSessionOpened(sender: (String) -> Boolean): Long {
        synchronized(stateGate) {
            if (isDetachedFlag) {
                return -1L
            }
            val epoch = ++latestSessionEpoch
            connectingSender = sender
            activeSender = null
            connectedPeerDeviceId = null
            awaitingChallenge = true
            awaitingHelloAck = false
            pendingChallengeNonce = null
            catchUpCompleted = false
            sessionCatchUpCursorSeq = 0L
            return epoch
        }
    }

    /**
     * Clears session state only if [sender] matches the current connecting or active session,
     * preventing a stale closing socket from clobbering a newer connection.
     */
    fun onSessionClosed(sender: (String) -> Boolean, fallbackStatus: ConnectionStatus, detail: String) {
        val shouldEmit: Boolean
        synchronized(stateGate) {
            if (isDetachedFlag) {
                shouldEmit = false
            } else {
                val matches = (connectingSender === sender) || (activeSender === sender)
                if (matches) {
                    connectingSender = null
                    activeSender = null
                    connectedPeerDeviceId = null
                    awaitingChallenge = false
                    awaitingHelloAck = false
                    pendingChallengeNonce = null
                    catchUpCompleted = false
                    sessionCatchUpCursorSeq = 0L
                    underlyingStatus = fallbackStatus
                    underlyingDetail = detail
                    shouldEmit = !isPausedFlag
                } else {
                    shouldEmit = false
                }
            }
        }
        if (shouldEmit && !isDetached) {
            onStatusChanged(fallbackStatus, detail)
        }
    }

    /**
     * Decodes, validates, and processes an inbound v1 JSON frame from [sender].
     * Throws [ProtocolViolationException] (`4002`/`4003`/`4004`) when the frame violates v1 rules.
     */
    fun handleIncomingMessage(rawJson: String, sender: (String) -> Boolean) {
        if (isDetached) {
            return
        }
        val message = SyncProtocol.decode(rawJson)

        val currentState = synchronized(stateGate) {
            if (isDetachedFlag) {
                return
            }
            Triple(awaitingChallenge, awaitingHelloAck, connectingSender === sender || activeSender === sender)
        }
        val isAwaitingChallenge = currentState.first
        val isAwaitingHelloAck = currentState.second
        val isCurrentSession = currentState.third

        if (!isCurrentSession) {
            // Allow direct unit test / standalone calls only if no session has been opened yet?
            // Ignore stale socket frames safely.
            log.warn("Ignored inbound frame from inactive WebSocket session.")
            return
        }

        when (message) {
            is SyncMessage.Challenge -> {
                if (!isAwaitingChallenge) {
                    throw ProtocolViolationException(
                        ProtocolConstants.CLOSE_MALFORMED,
                        "Unexpected challenge message."
                    )
                }
                handleChallenge(message, sender)
            }

            is SyncMessage.HelloAck -> {
                if (!isAwaitingHelloAck) {
                    throw ProtocolViolationException(
                        ProtocolConstants.CLOSE_MALFORMED,
                        "Unexpected hello_ack message."
                    )
                }
                handleHelloAck(message, sender)
            }

            is SyncMessage.Hello -> {
                throw ProtocolViolationException(
                    ProtocolConstants.CLOSE_MALFORMED,
                    "Client does not accept inbound hello messages."
                )
            }

            else -> {
                if (isAwaitingChallenge || isAwaitingHelloAck) {
                    throw ProtocolViolationException(
                        ProtocolConstants.CLOSE_MALFORMED,
                        "Received sync message before handshake completed."
                    )
                }
                when (message) {
                    is SyncMessage.ClipPush -> handleClipPush(message, sender)
                    is SyncMessage.Ack -> handleAck(message)
                    is SyncMessage.HistoryBatch -> handleHistoryBatch(message, sender)
                    is SyncMessage.ItemPin -> handleItemPin(message)
                    is SyncMessage.ItemDelete -> handleItemDelete(message)
                    is SyncMessage.ClearUnpinned -> handleClearUnpinned(message)
                    else -> Unit
                }
            }
        }
    }

    /**
     * Handles a locally captured clipboard string (or explicit History item re-push).
     * OTPs are pushed live with `seq = null, persist_in_history = false` and never persisted.
     */
    fun handleLocalClipboardText(rawText: String, forcePushFromHistory: Boolean = false) {
        if (isDetached || isPaused) {
            return
        }

        val classified = TextClassifier.classify(rawText)
        when (classified.kind) {
            com.clipbridge.app.core.ClassifyResultKind.IGNORE -> return
            com.clipbridge.app.core.ClassifyResultKind.TOO_LARGE -> {
                log.warn("Skipped clipboard item exceeding ${TextClassifier.MAX_BYTES} UTF-8 bytes.")
                if (!isDetached) {
                    onTooLargeSkipped(NOTICE_TOO_LARGE_TEXT)
                }
                return
            }
            com.clipbridge.app.core.ClassifyResultKind.ACCEPT -> Unit
        }

        if (!forcePushFromHistory && echoSuppressor.shouldIgnoreLocalChange(classified.contentHash)) {
            return
        }

        echoSuppressor.recordLocalCopy(classified.contentHash)
        val nowMs = clockMs()

        if (!classified.persistInHistory || classified.contentType == ContentType.OTP) {
            val otpJson = SyncProtocol.encode(
                SyncMessage.ClipPush(
                    id = UUID.randomUUID().toString(),
                    seq = null,
                    originDeviceId = localDeviceId,
                    contentType = ContentType.OTP.wireName,
                    persistInHistory = false,
                    text = classified.normalizedText,
                    contentHash = classified.contentHash,
                    createdAtMs = nowMs
                )
            )
            sendIfAuthenticated(otpJson)
            return
        }

        val seq = historyRepository.allocateNextSeq(localDeviceId)
        val item = ClipItem(
            id = UUID.randomUUID().toString(),
            originDeviceId = localDeviceId,
            seq = seq,
            contentType = classified.contentType!!,
            text = classified.normalizedText,
            contentHash = classified.contentHash,
            createdAtMs = nowMs,
            isPinned = false,
            isDeleted = false,
            deletedAtMs = null,
            updatedAtMs = nowMs
        )

        val upsert = historyRepository.upsertItem(item)
        if (upsert.inserted || upsert.deduplicated) {
            onHistoryChanged()
        }
        if (upsert.skippedByWatermark) {
            return
        }

        val pushJson = SyncProtocol.encode(
            SyncMessage.ClipPush(
                id = item.id,
                seq = item.seq,
                originDeviceId = item.originDeviceId,
                contentType = item.contentType.wireName,
                persistInHistory = true,
                text = item.text,
                contentHash = item.contentHash,
                createdAtMs = item.createdAtMs
            )
        )
        sendIfAuthenticated(pushJson)
    }

    /**
     * Handles a locally captured/shared image whose bytes are already staged in [LocalMediaStore].
     * Persists metadata to Room, invokes [onMediaUploadRequested] asynchronously (never blocking WS text frames),
     * and emits WS `clip_push` with `content_type = "image"` once the HTTP PUT succeeds.
     */
    fun handleLocalImage(
        mediaId: String,
        mimeType: String,
        byteSize: Long,
        width: Int,
        height: Int,
        sha256Hex: String,
        forcePushFromHistory: Boolean = false
    ) {
        if (isDetached || isPaused) {
            return
        }
        if (!LocalMediaStore.validateMediaId(mediaId)) {
            log.warn("Rejected local image with invalid mediaId '$mediaId'.")
            return
        }
        val normalizedMime = LocalMediaStore.normalizeMimeType(mimeType) ?: run {
            log.warn("Rejected local image with unsupported mimeType '$mimeType'.")
            return
        }
        if (byteSize <= 0L || byteSize > LocalMediaStore.MAX_IMAGE_BYTES) {
            log.warn("Skipped image exceeding ${LocalMediaStore.MAX_IMAGE_BYTES} bytes (got $byteSize).")
            if (!isDetached) {
                onTooLargeSkipped(NOTICE_TOO_LARGE_IMAGE)
            }
            return
        }
        val normalizedHash = sha256Hex.trim().lowercase()
        if (!SHA256_HEX_REGEX.matches(normalizedHash)) {
            log.warn("Rejected local image with invalid contentHash.")
            return
        }
        if (!forcePushFromHistory && echoSuppressor.shouldIgnoreLocalChange(normalizedHash)) {
            return
        }

        echoSuppressor.recordLocalCopy(normalizedHash)
        val nowMs = clockMs()
        val seq = historyRepository.allocateNextSeq(localDeviceId)
        val normalizedWidth = maxOf(0, width)
        val normalizedHeight = maxOf(0, height)
        val item = ClipItem(
            id = UUID.randomUUID().toString(),
            originDeviceId = localDeviceId,
            seq = seq,
            contentType = ContentType.IMAGE,
            text = "",
            contentHash = normalizedHash,
            createdAtMs = nowMs,
            isPinned = false,
            isDeleted = false,
            deletedAtMs = null,
            updatedAtMs = nowMs,
            mediaId = mediaId,
            mimeType = normalizedMime,
            byteSize = byteSize,
            width = normalizedWidth,
            height = normalizedHeight
        )

        val upsert = historyRepository.upsertItem(item)
        if (upsert.skippedByWatermark) {
            deleteLocalMedia(mediaId)
            return
        }

        var pushItem = item
        if (upsert.deduplicated && upsert.item != null) {
            val existing = upsert.item
            val existingMediaId = existing.mediaId
            if (existingMediaId != item.mediaId) {
                if (existingMediaId != null && mediaFileExists(existingMediaId)) {
                    deleteLocalMedia(mediaId)
                    pushItem = existing
                } else {
                    historyRepository.updateItemMedia(
                        id = existing.id,
                        mediaId = mediaId,
                        mimeType = normalizedMime,
                        byteSize = byteSize,
                        width = normalizedWidth,
                        height = normalizedHeight,
                        updatedAtMs = nowMs
                    )
                    pushItem = existing.copy(
                        mediaId = mediaId,
                        mimeType = normalizedMime,
                        byteSize = byteSize,
                        width = normalizedWidth,
                        height = normalizedHeight,
                        updatedAtMs = maxOf(existing.updatedAtMs, nowMs)
                    )
                }
            } else {
                pushItem = existing
            }
        }

        if (upsert.inserted || upsert.deduplicated) {
            onHistoryChanged()
        }

        val finalMediaId = pushItem.mediaId ?: mediaId
        historyRepository.markMediaPendingUpload(finalMediaId, pushItem.id)

        onMediaUploadRequested(pushItem) { uploaded ->
            if (!uploaded || isDetached) {
                if (!uploaded) {
                    log.warn("Skipping WS clip_push for image '${pushItem.id}' because HTTP upload failed.")
                }
                return@onMediaUploadRequested
            }
            historyRepository.clearMediaPendingUpload(finalMediaId)
            val pushJson = SyncProtocol.encode(
                SyncMessage.ClipPush(
                    id = item.id,
                    seq = item.seq,
                    originDeviceId = item.originDeviceId,
                    contentType = ContentType.IMAGE.wireName,
                    persistInHistory = true,
                    text = "",
                    contentHash = item.contentHash,
                    createdAtMs = item.createdAtMs,
                    mediaId = pushItem.mediaId,
                    mimeType = pushItem.mimeType,
                    byteSize = pushItem.byteSize,
                    width = pushItem.width,
                    height = pushItem.height
                )
            )
            sendIfAuthenticated(pushJson)
        }
    }

    /**
     * Marks [mediaId] as uploaded after HTTP `PUT /media/{id}` returns 200 OK.
     */
    fun onMediaUploadCompleted(mediaId: String) {
        if (mediaId.isBlank()) {
            return
        }
        historyRepository.clearMediaPendingUpload(mediaId)
    }

    /**
     * Resumes offline catch-up after pending local media uploads complete, sending any newly
     * unblocked `history_batch` and tombstone frames in strict `seq` order.
     */
    fun resumeCatchUpAfterPendingUpload(): Boolean {
        val sender: (String) -> Boolean
        val peerDeviceId: String
        val epoch: Long
        val afterSeq: Long
        synchronized(stateGate) {
            val currentSender = activeSender
            val currentPeer = connectedPeerDeviceId
            if (isDetachedFlag || currentSender == null || currentPeer == null) {
                return false
            }
            sender = currentSender
            peerDeviceId = currentPeer
            epoch = latestSessionEpoch
            afterSeq = sessionCatchUpCursorSeq
        }

        val localWatermark = historyRepository.getLastClearedBeforeMs()
        val entries = ArrayList<CatchUpEntry>()
        val (highestProcessedSeq, _) = appendMissedLocalCatchUpEntries(
            entries = entries,
            afterSeq = afterSeq,
            localWatermark = localWatermark
        )

        if (entries.isEmpty()) {
            synchronized(stateGate) {
                if (latestSessionEpoch == epoch) {
                    sessionCatchUpCursorSeq = maxOf(sessionCatchUpCursorSeq, highestProcessedSeq)
                }
            }
            return true
        }

        val pendingMetadataEntries = ArrayList<Pair<MetadataKey, Long>>()
        for (entry in entries) {
            if (!isSessionEpochCurrent(epoch)) {
                return false
            }
            if (!safeSend(sender, entry.json)) {
                return false
            }
            if (entry.metadataEntries.isNotEmpty()) {
                pendingMetadataEntries.addAll(entry.metadataEntries)
            }
        }

        synchronized(stateGate) {
            if (latestSessionEpoch != epoch) {
                return false
            }
            if (pendingMetadataEntries.isNotEmpty()) {
                recordSentMetadataLocked(peerDeviceId, pendingMetadataEntries)
            }
            sessionCatchUpCursorSeq = maxOf(sessionCatchUpCursorSeq, highestProcessedSeq)
        }
        return true
    }

    /**
     * Pins or unpins a history item locally and sends `item_pin` when connected.
     * Records the metadata cursor only if `sender(json)` returns `true`.
     */
    fun pinItem(id: String, pinned: Boolean): Boolean {
        if (isDetached || id.isBlank()) {
            return false
        }
        val nowMs = clockMs()
        if (!historyRepository.setPinned(id, pinned, nowMs)) {
            return false
        }
        if (!isDetached) {
            onHistoryChanged()
        }
        val json = SyncProtocol.encode(
            SyncMessage.ItemPin(
                id = id,
                isPinned = pinned,
                updatedAtMs = nowMs,
                originDeviceId = localDeviceId
            )
        )
        val (sent, peerDeviceId, sentEpoch) = sendIfAuthenticatedWithInfo(json)
        if (sent && peerDeviceId != null) {
            recordLiveSentMetadataIfCompleted(
                peerDeviceId = peerDeviceId,
                sentEpoch = sentEpoch,
                key = MetadataKey(id = id, isDeleted = false, isPinned = pinned),
                updatedMs = nowMs
            )
        }
        return true
    }

    /**
     * Tombstones a history item locally and sends `item_delete` when connected.
     * Records the metadata cursor only if `sender(json)` returns `true`.
     */
    fun deleteItem(id: String): Boolean {
        if (isDetached || id.isBlank()) {
            return false
        }
        val nowMs = clockMs()
        if (!historyRepository.deleteItem(id, nowMs)) {
            return false
        }
        if (!isDetached) {
            onHistoryChanged()
        }
        val json = SyncProtocol.encode(
            SyncMessage.ItemDelete(
                id = id,
                deletedAtMs = nowMs,
                originDeviceId = localDeviceId
            )
        )
        val (sent, peerDeviceId, sentEpoch) = sendIfAuthenticatedWithInfo(json)
        if (sent && peerDeviceId != null) {
            recordLiveSentMetadataIfCompleted(
                peerDeviceId = peerDeviceId,
                sentEpoch = sentEpoch,
                key = MetadataKey(id = id, isDeleted = true, isPinned = false),
                updatedMs = nowMs
            )
        }
        return true
    }

    /**
     * Advances the clear-unpinned watermark, tombstones unpinned items at or before `nowMs`,
     * and sends `clear_unpinned` if connected.
     */
    fun clearUnpinned() {
        if (isDetached) {
            return
        }
        val nowMs = clockMs()
        historyRepository.applyClearUnpinned(nowMs, localDeviceId)
        if (!isDetached) {
            onHistoryChanged()
        }
        val json = SyncProtocol.encode(
            SyncMessage.ClearUnpinned(
                clearedBeforeMs = nowMs,
                originDeviceId = localDeviceId
            )
        )
        sendIfAuthenticated(json)
    }

    private fun handleChallenge(challenge: SyncMessage.Challenge, sender: (String) -> Boolean) {
        if (challenge.nonce.isBlank()) {
            throw ProtocolViolationException(ProtocolConstants.CLOSE_MALFORMED, "Challenge nonce must not be blank.")
        }
        val nowMs = clockMs()
        val authProof = PairingAuth.computeHmacHex(
            secretBase64 = pairingSecretBase64,
            deviceId = localDeviceId,
            timestampMs = nowMs,
            nonceBase64 = challenge.nonce
        )
        val lastSeen = if (expectedPeerDeviceId.isNotBlank()) {
            mapOf(expectedPeerDeviceId to historyRepository.getLastAckedSeq(expectedPeerDeviceId))
        } else {
            emptyMap()
        }
        val helloJson = SyncProtocol.encode(
            SyncMessage.Hello(
                deviceId = localDeviceId,
                deviceName = deviceName,
                timestampMs = nowMs,
                nonce = challenge.nonce,
                authProof = authProof,
                lastSeenSeqByPeer = lastSeen,
                lastClearedBeforeMs = historyRepository.getLastClearedBeforeMs()
            )
        )
        val sent = try {
            sender(helloJson)
        } catch (ex: Exception) {
            log.warn("Failed sending hello: ${ex.message ?: ex.javaClass.simpleName}")
            false
        }
        if (sent) {
            synchronized(stateGate) {
                if (connectingSender === sender) {
                    awaitingChallenge = false
                    awaitingHelloAck = true
                    pendingChallengeNonce = challenge.nonce
                }
            }
        } else {
            log.warn("WebSocket send returned false for hello frame.")
        }
    }

    private fun handleHelloAck(helloAck: SyncMessage.HelloAck, sender: (String) -> Boolean) {
        if (helloAck.deviceId.isBlank()) {
            throw ProtocolViolationException(ProtocolConstants.CLOSE_MALFORMED, "hello_ack device_id must not be blank.")
        }
        for ((peerId, seq) in helloAck.lastSeenSeqByPeer) {
            if (peerId.isBlank() || seq < 0L) {
                throw ProtocolViolationException(
                    ProtocolConstants.CLOSE_MALFORMED,
                    "hello_ack last_seen_seq_by_peer entries must have non-blank keys and non-negative seq."
                )
            }
        }

        val activeEpoch: Long
        val shouldEmitConnected: Boolean
        synchronized(stateGate) {
            if (connectingSender !== sender) {
                return
            }
            activeEpoch = latestSessionEpoch
            activeSender = sender
            connectedPeerDeviceId = helloAck.deviceId
            awaitingChallenge = false
            awaitingHelloAck = false
            pendingChallengeNonce = null
            catchUpCompleted = false
            underlyingStatus = ConnectionStatus.Connected
            underlyingDetail = DETAIL_CONNECTED
            shouldEmitConnected = !isPausedFlag
        }

        if (shouldEmitConnected && !isDetached) {
            onStatusChanged(ConnectionStatus.Connected, DETAIL_CONNECTED)
        }

        val peerLastAckedSeq = helloAck.lastSeenSeqByPeer[localDeviceId] ?: 0L
        synchronized(stateGate) {
            if (latestSessionEpoch == activeEpoch) {
                sessionCatchUpCursorSeq = peerLastAckedSeq
            }
        }
        val catchUpPlan = buildCatchUpEntries(
            peerDeviceId = helloAck.deviceId,
            peerLastAckedSeq = peerLastAckedSeq,
            peerClearedBeforeMs = helloAck.lastClearedBeforeMs
        )

        val pendingMetadataEntries = ArrayList<Pair<MetadataKey, Long>>()
        var sentCount = 0
        for (entry in catchUpPlan.entries) {
            if (!isSessionEpochCurrent(activeEpoch)) {
                return
            }
            val sent = try {
                sender(entry.json)
            } catch (ex: Exception) {
                log.warn("Catch-up send failed: ${ex.message ?: ex.javaClass.simpleName}")
                false
            }
            if (!sent) {
                // Fail closed: do NOT advance SentMetadataCursor if any catch-up frame failed,
                // because later frames may carry older updatedAtMs timestamps.
                log.warn("Stopped catch-up after ws.send returned false (sent $sentCount/${catchUpPlan.entries.size}).")
                return
            }
            sentCount++
            if (entry.metadataEntries.isNotEmpty()) {
                pendingMetadataEntries.addAll(entry.metadataEntries)
            }
        }

        val hasPendingUploads: Boolean
        synchronized(stateGate) {
            if (latestSessionEpoch != activeEpoch) {
                return
            }
            if (pendingMetadataEntries.isNotEmpty()) {
                recordSentMetadataLocked(helloAck.deviceId, pendingMetadataEntries)
            }
            sessionCatchUpCursorSeq = maxOf(sessionCatchUpCursorSeq, catchUpPlan.highestProcessedSeq)
            catchUpCompleted = true
            hasPendingUploads = catchUpPlan.blockedOnPendingUpload ||
                historyRepository.getPendingUploadMediaIds().isNotEmpty()
        }
        log.info("Authenticated peer ${helloAck.deviceId}; sent $sentCount catch-up frame(s).")
        if (hasPendingUploads && !isDetached) {
            onPendingMediaUploadsAvailable()
        }
    }

    private fun handleClipPush(msg: SyncMessage.ClipPush, sender: (String) -> Boolean) {
        val contentType = ContentType.fromWireName(msg.contentType)
        if (contentType == null) {
            // Schema v1 Section 8: ignore unknown future content types without closing the socket.
            log.info("Ignored clip_push '${msg.id}' with unsupported content_type '${msg.contentType}'.")
            return
        }

        if (contentType == ContentType.IMAGE) {
            handleImageClipPush(msg, sender)
            return
        }

        val normalized = TextClassifier.normalizeNewlines(msg.text)
        if (normalized.toByteArray(Charsets.UTF_8).size > TextClassifier.MAX_BYTES) {
            throw ProtocolViolationException(
                ProtocolConstants.CLOSE_OVERSIZED,
                "clip_push text exceeded ${TextClassifier.MAX_BYTES} UTF-8 bytes."
            )
        }
        val hash = TextClassifier.computeHash(normalized)

        // Defense in depth: OTPs are never persisted and never emit persistence acks.
        if (contentType == ContentType.OTP || !msg.persistInHistory) {
            if (!isDetached && !isPaused) {
                onRemoteClipboardApply(normalized, hash)
            }
            return
        }

        val seq = msg.seq
        if (seq == null || seq <= 0L) {
            throw ProtocolViolationException(
                ProtocolConstants.CLOSE_MALFORMED,
                "Persisted clip_push requires a positive seq."
            )
        }

        val item = ClipItem(
            id = msg.id,
            originDeviceId = msg.originDeviceId,
            seq = seq,
            contentType = contentType,
            text = normalized,
            contentHash = hash,
            createdAtMs = msg.createdAtMs,
            isPinned = false,
            isDeleted = false,
            deletedAtMs = null,
            updatedAtMs = msg.createdAtMs
        )

        val prevAckedSeq = historyRepository.getLastAckedSeq(msg.originDeviceId)
        val seenInRecentRing = wasRecentlySeen(msg.id, msg.originDeviceId, seq)

        val result = historyRepository.upsertItem(item)
        val matchesExistingRow =
            result.deduplicated &&
                result.item != null &&
                (result.item.id == item.id ||
                    (result.item.originDeviceId == item.originDeviceId && result.item.seq == item.seq))
        val isExactReplay =
            matchesExistingRow ||
                seenInRecentRing ||
                (result.deduplicated && seq <= prevAckedSeq)

        if (!isDetached && (result.inserted || (result.deduplicated && !isExactReplay))) {
            onHistoryChanged()
        }

        // Apply clipboard write (and echo suppression in ClipboardWriter) BEFORE advancing cursor and sending ack
        // (matching commit 91e6423 ordering).
        if (!isDetached && !isPaused && !isExactReplay && !result.skippedByWatermark) {
            onRemoteClipboardApply(normalized, hash)
        }

        historyRepository.advanceAckedSeq(msg.originDeviceId, seq)
        recordRecentlySeen(msg.id, msg.originDeviceId, seq)

        val ackJson = SyncProtocol.encode(
            SyncMessage.Ack(
                id = item.id,
                originDeviceId = item.originDeviceId,
                seq = item.seq
            )
        )
        safeSend(sender, ackJson)
    }

    private fun handleImageClipPush(msg: SyncMessage.ClipPush, sender: (String) -> Boolean) {
        val seq = msg.seq
        if (seq == null || seq <= 0L) {
            throw ProtocolViolationException(
                ProtocolConstants.CLOSE_MALFORMED,
                "Persisted image clip_push requires a positive seq."
            )
        }
        val validated = validateInboundImageFields(
            mediaIdRaw = msg.mediaId,
            mimeTypeRaw = msg.mimeType,
            byteSize = msg.byteSize,
            contentHashRaw = msg.contentHash
        )

        val item = ClipItem(
            id = msg.id,
            originDeviceId = msg.originDeviceId,
            seq = seq,
            contentType = ContentType.IMAGE,
            text = "",
            contentHash = validated.contentHash,
            createdAtMs = msg.createdAtMs,
            isPinned = false,
            isDeleted = false,
            deletedAtMs = null,
            updatedAtMs = msg.createdAtMs,
            mediaId = validated.mediaId,
            mimeType = validated.mimeType,
            byteSize = validated.byteSize,
            width = maxOf(0, msg.width),
            height = maxOf(0, msg.height)
        )

        val prevAckedSeq = historyRepository.getLastAckedSeq(msg.originDeviceId)
        val seenInRecentRing = wasRecentlySeen(msg.id, msg.originDeviceId, seq)
        val result = historyRepository.upsertItem(item)
        val matchesExistingRow =
            result.deduplicated &&
                result.item != null &&
                (result.item.id == item.id ||
                    (result.item.originDeviceId == item.originDeviceId && result.item.seq == item.seq))
        val isExactReplay =
            matchesExistingRow ||
                seenInRecentRing ||
                (result.deduplicated && seq <= prevAckedSeq)

        if (!isDetached && (result.inserted || (result.deduplicated && !isExactReplay))) {
            onHistoryChanged()
        }

        val sendAckNow = {
            historyRepository.advanceAckedSeq(msg.originDeviceId, seq)
            recordRecentlySeen(msg.id, msg.originDeviceId, seq)
            val ackJson = SyncProtocol.encode(
                SyncMessage.Ack(
                    id = item.id,
                    originDeviceId = item.originDeviceId,
                    seq = item.seq
                )
            )
            safeSend(sender, ackJson)
            Unit
        }

        if (isExactReplay || result.skippedByWatermark) {
            if (!isDetached && !result.skippedByWatermark) {
                onHistoryBatchImageReceived(item)
            }
            sendAckNow()
            return
        }

        val shouldWriteClipboard = !isDetached && !isPaused
        onRemoteImageReceived(item, shouldWriteClipboard, sendAckNow)
    }

    private fun handleAck(msg: SyncMessage.Ack) {
        if (msg.seq < 0L) {
            throw ProtocolViolationException(ProtocolConstants.CLOSE_MALFORMED, "ack seq must be non-negative.")
        }
        historyRepository.advanceAckedSeq(msg.originDeviceId, msg.seq)
    }

    private fun handleHistoryBatch(msg: SyncMessage.HistoryBatch, sender: (String) -> Boolean) {
        var anyChanged = false
        val highestByOrigin = LinkedHashMap<String, Pair<String, Long>>()

        for (entry in msg.items) {
            if (entry.id.isBlank()) {
                throw ProtocolViolationException(ProtocolConstants.CLOSE_MALFORMED, "history_batch item id must not be blank.")
            }
            if (entry.originDeviceId.isBlank()) {
                throw ProtocolViolationException(ProtocolConstants.CLOSE_MALFORMED, "history_batch item origin_device_id must not be blank.")
            }
            if (entry.contentType.isBlank()) {
                throw ProtocolViolationException(ProtocolConstants.CLOSE_MALFORMED, "history_batch item content_type must not be blank.")
            }
            if (entry.seq <= 0L) {
                throw ProtocolViolationException(ProtocolConstants.CLOSE_MALFORMED, "history_batch item seq must be positive.")
            }

            val contentType = ContentType.fromWireName(entry.contentType) ?: continue
            if (contentType == ContentType.OTP) {
                // OTPs must never be persisted even if mistakenly sent in a history_batch.
                continue
            }

            if (contentType == ContentType.IMAGE) {
                val validated = validateInboundImageFields(
                    mediaIdRaw = entry.mediaId,
                    mimeTypeRaw = entry.mimeType,
                    byteSize = entry.byteSize,
                    contentHashRaw = entry.contentHash
                )
                val item = ClipItem(
                    id = entry.id,
                    originDeviceId = entry.originDeviceId,
                    seq = entry.seq,
                    contentType = ContentType.IMAGE,
                    text = "",
                    contentHash = validated.contentHash,
                    createdAtMs = entry.createdAtMs,
                    isPinned = entry.isPinned,
                    isDeleted = false,
                    deletedAtMs = null,
                    updatedAtMs = entry.createdAtMs,
                    mediaId = validated.mediaId,
                    mimeType = validated.mimeType,
                    byteSize = validated.byteSize,
                    width = maxOf(0, entry.width),
                    height = maxOf(0, entry.height)
                )
                val result = historyRepository.upsertItem(item)
                if (result.inserted || result.deduplicated) {
                    anyChanged = true
                }
                if (!isDetached && !result.skippedByWatermark) {
                    onHistoryBatchImageReceived(item)
                }
                val current = highestByOrigin[entry.originDeviceId]
                if (current == null || entry.seq > current.second) {
                    highestByOrigin[entry.originDeviceId] = entry.id to entry.seq
                }
                continue
            }

            val normalized = TextClassifier.normalizeNewlines(entry.text)
            if (normalized.toByteArray(Charsets.UTF_8).size > TextClassifier.MAX_BYTES) {
                throw ProtocolViolationException(
                    ProtocolConstants.CLOSE_OVERSIZED,
                    "history_batch item text exceeded ${TextClassifier.MAX_BYTES} UTF-8 bytes."
                )
            }

            val item = ClipItem(
                id = entry.id,
                originDeviceId = entry.originDeviceId,
                seq = entry.seq,
                contentType = contentType,
                text = normalized,
                contentHash = TextClassifier.computeHash(normalized),
                createdAtMs = entry.createdAtMs,
                isPinned = entry.isPinned,
                isDeleted = false,
                deletedAtMs = null,
                updatedAtMs = entry.createdAtMs
            )

            // History-only rule: NEVER overwrite the OS clipboard on history_batch.
            val result = historyRepository.upsertItem(item)
            if (result.inserted || result.deduplicated) {
                anyChanged = true
            }

            val current = highestByOrigin[entry.originDeviceId]
            if (current == null || entry.seq > current.second) {
                highestByOrigin[entry.originDeviceId] = entry.id to entry.seq
            }
        }

        if (anyChanged && !isDetached) {
            onHistoryChanged()
        }

        for ((originDeviceId, highest) in highestByOrigin) {
            historyRepository.advanceAckedSeq(originDeviceId, highest.second)
            val ackJson = SyncProtocol.encode(
                SyncMessage.Ack(
                    id = highest.first,
                    originDeviceId = originDeviceId,
                    seq = highest.second
                )
            )
            safeSend(sender, ackJson)
        }
    }

    private fun handleItemPin(msg: SyncMessage.ItemPin) {
        if (historyRepository.setPinned(msg.id, msg.isPinned, msg.updatedAtMs) && !isDetached) {
            onHistoryChanged()
        }
    }

    private fun handleItemDelete(msg: SyncMessage.ItemDelete) {
        if (historyRepository.deleteItem(msg.id, msg.deletedAtMs) && !isDetached) {
            onHistoryChanged()
        }
    }

    private fun handleClearUnpinned(msg: SyncMessage.ClearUnpinned) {
        historyRepository.applyClearUnpinned(msg.clearedBeforeMs, msg.originDeviceId)
        if (!isDetached) {
            onHistoryChanged()
        }
    }

    private fun validateInboundImageFields(
        mediaIdRaw: String?,
        mimeTypeRaw: String?,
        byteSize: Long,
        contentHashRaw: String
    ): ValidatedImageFields {
        val mediaId = mediaIdRaw?.trim().orEmpty()
        if (!LocalMediaStore.validateMediaId(mediaId)) {
            throw ProtocolViolationException(
                ProtocolConstants.CLOSE_MALFORMED,
                "Invalid media_id format."
            )
        }
        val mimeType = LocalMediaStore.normalizeMimeType(mimeTypeRaw)
            ?: throw ProtocolViolationException(
                ProtocolConstants.CLOSE_MALFORMED,
                "Unsupported or missing image mime_type '${mimeTypeRaw ?: ""}'."
            )
        if (byteSize <= 0L) {
            throw ProtocolViolationException(
                ProtocolConstants.CLOSE_MALFORMED,
                "Image byte_size must be positive."
            )
        }
        if (byteSize > LocalMediaStore.MAX_IMAGE_BYTES) {
            throw ProtocolViolationException(
                ProtocolConstants.CLOSE_OVERSIZED,
                "Image byte_size exceeded ${LocalMediaStore.MAX_IMAGE_BYTES} bytes."
            )
        }
        if (!SHA256_HEX_REGEX.matches(contentHashRaw)) {
            throw ProtocolViolationException(
                ProtocolConstants.CLOSE_MALFORMED,
                "Invalid image content_hash."
            )
        }
        return ValidatedImageFields(
            mediaId = mediaId,
            mimeType = mimeType,
            byteSize = byteSize,
            contentHash = contentHashRaw
        )
    }

    private fun buildCatchUpEntries(
        peerDeviceId: String,
        peerLastAckedSeq: Long,
        peerClearedBeforeMs: Long
    ): CatchUpPlan {
        val entries = ArrayList<CatchUpEntry>()

        val cursorUpdatedMs: Long
        val queryAfterUpdatedMs: Long
        val keysAtCursor: Set<MetadataKey>?
        synchronized(stateGate) {
            val cursor = lastSentMetadataByPeer[peerDeviceId]
            if (cursor != null) {
                cursorUpdatedMs = cursor.updatedMs
                queryAfterUpdatedMs = if (cursor.updatedMs <= 0L) -1L else cursor.updatedMs - 1L
                keysAtCursor = HashSet(cursor.keysAtUpdatedMs)
            } else {
                cursorUpdatedMs = 0L
                queryAfterUpdatedMs = -1L
                keysAtCursor = null
            }
        }

        val localWatermark = historyRepository.getLastClearedBeforeMs()
        if (localWatermark > peerClearedBeforeMs) {
            entries.add(
                CatchUpEntry(
                    json = SyncProtocol.encode(
                        SyncMessage.ClearUnpinned(
                            clearedBeforeMs = localWatermark,
                            originDeviceId = localDeviceId
                        )
                    ),
                    metadataEntries = emptyList()
                )
            )
        }

        val (highestProcessedSeq, blockedOnPendingUpload) = appendMissedLocalCatchUpEntries(
            entries = entries,
            afterSeq = peerLastAckedSeq,
            localWatermark = localWatermark
        )

        appendOfflineMetadataEntries(
            entries = entries,
            originDeviceId = localDeviceId,
            localWatermark = localWatermark,
            queryAfterUpdatedMs = queryAfterUpdatedMs,
            cursorUpdatedMs = cursorUpdatedMs,
            keysAtCursor = keysAtCursor,
            skipMissedAboveSeq = peerLastAckedSeq
        )

        if (peerDeviceId != localDeviceId) {
            appendOfflineMetadataEntries(
                entries = entries,
                originDeviceId = peerDeviceId,
                localWatermark = localWatermark,
                queryAfterUpdatedMs = queryAfterUpdatedMs,
                cursorUpdatedMs = cursorUpdatedMs,
                keysAtCursor = keysAtCursor,
                skipMissedAboveSeq = null
            )
        }

        return CatchUpPlan(
            entries = entries,
            highestProcessedSeq = highestProcessedSeq,
            blockedOnPendingUpload = blockedOnPendingUpload
        )
    }

    private fun appendMissedLocalCatchUpEntries(
        entries: MutableList<CatchUpEntry>,
        afterSeq: Long,
        localWatermark: Long
    ): Pair<Long, Boolean> {
        val missedLocal = historyRepository.getMissedItemsSince(localDeviceId, afterSeq)
        val activeMissed = ArrayList<ClipItem>()
        val missedTombstones = ArrayList<ClipItem>()
        var highestProcessedSeq = afterSeq
        var blockedOnPendingUpload = false

        for (item in missedLocal) {
            if (item.contentType == ContentType.OTP) {
                highestProcessedSeq = maxOf(highestProcessedSeq, item.seq)
                continue
            }
            if (item.isDeleted) {
                if (shouldEmitCatchUpDelete(item, localWatermark)) {
                    missedTombstones.add(item)
                }
                highestProcessedSeq = maxOf(highestProcessedSeq, item.seq)
            } else {
                if (item.contentType == ContentType.IMAGE &&
                    !item.mediaId.isNullOrBlank() &&
                    historyRepository.isMediaPendingUpload(item.mediaId)
                ) {
                    // Stop catch-up batching before any un-uploaded image so the peer's
                    // last_acked_seq never advances past an un-uploaded binary payload.
                    blockedOnPendingUpload = true
                    break
                }
                activeMissed.add(item)
                highestProcessedSeq = maxOf(highestProcessedSeq, item.seq)
            }
        }

        appendHistoryBatchEntries(entries, activeMissed)

        for (deleted in missedTombstones) {
            entries.add(
                CatchUpEntry(
                    json = SyncProtocol.encode(
                        SyncMessage.ItemDelete(
                            id = deleted.id,
                            deletedAtMs = deleted.deletedAtMs ?: deleted.updatedAtMs,
                            originDeviceId = deleted.originDeviceId
                        )
                    ),
                    metadataEntries = listOf(
                        MetadataKey(deleted.id, isDeleted = true, isPinned = deleted.isPinned) to deleted.updatedAtMs
                    )
                )
            )
        }

        return highestProcessedSeq to blockedOnPendingUpload
    }

    private fun appendHistoryBatchEntries(
        entries: MutableList<CatchUpEntry>,
        activeItems: List<ClipItem>
    ) {
        if (activeItems.isEmpty()) {
            return
        }

        val chunkItems = ArrayList<WireHistoryItem>(minOf(activeItems.size, MAX_BATCH_ITEMS))
        val chunkMeta = ArrayList<Pair<MetadataKey, Long>>(minOf(activeItems.size, MAX_BATCH_ITEMS))
        var chunkBytes = BASE_BATCH_OVERHEAD_BYTES

        for (item in activeItems) {
            val wire = WireHistoryItem(
                id = item.id,
                originDeviceId = item.originDeviceId,
                seq = item.seq,
                contentType = item.contentType.wireName,
                text = item.text,
                contentHash = item.contentHash,
                createdAtMs = item.createdAtMs,
                isPinned = item.isPinned,
                mediaId = item.mediaId,
                mimeType = item.mimeType,
                byteSize = item.byteSize,
                width = item.width,
                height = item.height
            )
            val singleBatchBytes = SyncProtocol.encode(SyncMessage.HistoryBatch(listOf(wire)))
                .toByteArray(Charsets.UTF_8).size
            if (singleBatchBytes > MAX_FRAME_BYTES) {
                log.warn("Skipped history_batch item '${item.id}' because JSON size ($singleBatchBytes bytes) exceeds frame limit.")
                continue
            }

            val wireItemBytes = maxOf(0, singleBatchBytes - BASE_BATCH_OVERHEAD_BYTES)
            val separatorBytes = if (chunkItems.isNotEmpty()) 1 else 0
            if (chunkItems.isNotEmpty() &&
                (chunkItems.size >= MAX_BATCH_ITEMS || chunkBytes + separatorBytes + wireItemBytes > MAX_BATCH_BYTES)
            ) {
                entries.add(
                    CatchUpEntry(
                        json = SyncProtocol.encode(SyncMessage.HistoryBatch(chunkItems.toList())),
                        metadataEntries = chunkMeta.toList()
                    )
                )
                chunkItems.clear()
                chunkMeta.clear()
                chunkBytes = BASE_BATCH_OVERHEAD_BYTES
            }

            val addedSeparator = if (chunkItems.isNotEmpty()) 1 else 0
            chunkItems.add(wire)
            chunkMeta.add(MetadataKey(item.id, isDeleted = false, isPinned = item.isPinned) to item.updatedAtMs)
            chunkBytes += addedSeparator + wireItemBytes
        }

        if (chunkItems.isNotEmpty()) {
            entries.add(
                CatchUpEntry(
                    json = SyncProtocol.encode(SyncMessage.HistoryBatch(chunkItems.toList())),
                    metadataEntries = chunkMeta.toList()
                )
            )
        }
    }

    private fun appendOfflineMetadataEntries(
        entries: MutableList<CatchUpEntry>,
        originDeviceId: String,
        localWatermark: Long,
        queryAfterUpdatedMs: Long,
        cursorUpdatedMs: Long,
        keysAtCursor: Set<MetadataKey>?,
        skipMissedAboveSeq: Long?
    ) {
        val modified = historyRepository.getModifiedItemsSince(originDeviceId, queryAfterUpdatedMs)
        for (item in modified) {
            if (skipMissedAboveSeq != null && item.seq > skipMissedAboveSeq) {
                continue
            }
            if (item.updatedAtMs < cursorUpdatedMs) {
                continue
            }
            val key = MetadataKey(item.id, isDeleted = item.isDeleted, isPinned = item.isPinned)
            if (item.updatedAtMs == cursorUpdatedMs && keysAtCursor != null && key in keysAtCursor) {
                continue
            }

            if (item.isDeleted) {
                if (shouldEmitCatchUpDelete(item, localWatermark)) {
                    entries.add(
                        CatchUpEntry(
                            json = SyncProtocol.encode(
                                SyncMessage.ItemDelete(
                                    id = item.id,
                                    deletedAtMs = item.deletedAtMs ?: item.updatedAtMs,
                                    originDeviceId = localDeviceId
                                )
                            ),
                            metadataEntries = listOf(key to item.updatedAtMs)
                        )
                    )
                }
            } else if (item.isPinned || item.updatedAtMs > item.createdAtMs) {
                entries.add(
                    CatchUpEntry(
                        json = SyncProtocol.encode(
                            SyncMessage.ItemPin(
                                id = item.id,
                                isPinned = item.isPinned,
                                updatedAtMs = item.updatedAtMs,
                                originDeviceId = localDeviceId
                            )
                        ),
                        metadataEntries = listOf(key to item.updatedAtMs)
                    )
                )
            }
        }
    }

    private fun shouldEmitCatchUpDelete(item: ClipItem, localWatermark: Long): Boolean =
        item.isPinned ||
            item.createdAtMs > localWatermark ||
            item.deletedAtMs != localWatermark

    private fun isSessionEpochCurrent(epoch: Long): Boolean =
        synchronized(stateGate) { !isDetachedFlag && latestSessionEpoch == epoch }

    private fun recordSentMetadataLocked(
        peerDeviceId: String,
        entries: List<Pair<MetadataKey, Long>>
    ) {
        val cursor = lastSentMetadataByPeer.getOrPut(peerDeviceId) { SentMetadataCursor() }
        for ((key, updatedMs) in entries) {
            if (updatedMs > cursor.updatedMs) {
                cursor.updatedMs = updatedMs
                cursor.keysAtUpdatedMs.clear()
                cursor.keysAtUpdatedMs.add(key)
            } else if (updatedMs == cursor.updatedMs) {
                cursor.keysAtUpdatedMs.add(key)
            }
        }
    }

    private fun recordLiveSentMetadataIfCompleted(
        peerDeviceId: String,
        sentEpoch: Long,
        key: MetadataKey,
        updatedMs: Long
    ) {
        synchronized(stateGate) {
            if (latestSessionEpoch != sentEpoch || !catchUpCompleted) {
                return
            }
            recordSentMetadataLocked(peerDeviceId, listOf(key to updatedMs))
        }
    }

    private fun wasRecentlySeen(id: String, originDeviceId: String, seq: Long): Boolean =
        synchronized(stateGate) {
            id in recentSeenIds || (originDeviceId to seq) in recentSeenOriginSeqs
        }

    private fun recordRecentlySeen(id: String, originDeviceId: String, seq: Long) {
        synchronized(stateGate) {
            val pair = originDeviceId to seq
            if (id in recentSeenIds || pair in recentSeenOriginSeqs) {
                return
            }
            if (recentSeenOrder.size >= MAX_RECENT_SEEN_ENTRIES) {
                val evicted = recentSeenOrder.removeFirst()
                recentSeenIds.remove(evicted.id)
                recentSeenOriginSeqs.remove(evicted.originDeviceId to evicted.seq)
            }
            recentSeenIds.add(id)
            recentSeenOriginSeqs.add(pair)
            recentSeenOrder.addLast(SeenEntry(id, originDeviceId, seq))
        }
    }

    private fun sendIfAuthenticated(json: String): Boolean = sendIfAuthenticatedWithInfo(json).first

    private fun sendIfAuthenticatedWithInfo(json: String): Triple<Boolean, String?, Long> {
        val sender: ((String) -> Boolean)?
        val peerDeviceId: String?
        val epoch: Long
        synchronized(stateGate) {
            sender = activeSender
            peerDeviceId = connectedPeerDeviceId
            epoch = latestSessionEpoch
        }
        if (sender == null) {
            return Triple(false, null, 0L)
        }
        val sent = safeSend(sender, json)
        return Triple(sent, peerDeviceId, epoch)
    }

    private fun safeSend(sender: (String) -> Boolean, json: String): Boolean =
        try {
            sender(json)
        } catch (ex: Exception) {
            log.warn("Outbound sync send failed: ${ex.message ?: ex.javaClass.simpleName}")
            false
        }

    companion object {
        const val DETAIL_CONNECTED = "Connected"
        const val DETAIL_TAILSCALE_OFF = "Tailscale off"
        const val DETAIL_LAPTOP_UNREACHABLE = "Laptop unreachable"
        const val DETAIL_PAUSED = "Paused"
        const val NOTICE_TOO_LARGE_TEXT = "Skipped >512 KB copy"
        const val NOTICE_TOO_LARGE_IMAGE = "Skipped >15 MB image"

        const val MAX_BATCH_ITEMS = 50
        const val MAX_BATCH_BYTES = 768 * 1024
        const val MAX_FRAME_BYTES = 1024 * 1024
        private const val BASE_BATCH_OVERHEAD_BYTES = 39 // {"v":1,"type":"history_batch","items":[]}
        private const val MAX_RECENT_SEEN_ENTRIES = 1024
        private val SHA256_HEX_REGEX = Regex("^[0-9a-f]{64}$")
    }
}
