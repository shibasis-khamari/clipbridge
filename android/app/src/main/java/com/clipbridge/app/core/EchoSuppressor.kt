package com.clipbridge.app.core

/**
 * Prevents remote-to-local clipboard echo loops and suppresses duplicate local clipboard events.
 * Thread-safe; mirrors Windows EchoSuppressor.cs.
 */
class EchoSuppressor(
    private val clockMs: () -> Long,
    private val suppressWindowMs: Long = 2000L
) {
    private val gate = Any()
    private var lastRemoteHash: String? = null
    private var suppressUntilMs: Long = 0L
    private var lastLocalHash: String? = null

    init {
        require(suppressWindowMs >= 0L) { "suppressWindowMs must be non-negative." }
    }

    /**
     * Records a hash written to the local OS clipboard from a remote peer so subsequent OS events
     * for that hash are ignored during the suppression window.
     */
    fun recordRemoteWrite(hash: String) {
        require(hash.isNotEmpty()) { "hash must not be empty." }
        synchronized(gate) {
            lastRemoteHash = hash
            suppressUntilMs = clockMs() + suppressWindowMs
            // Remote write overwrote the OS clipboard, so the prior local hash is no longer current.
            lastLocalHash = null
        }
    }

    /**
     * Records a hash captured from a local user copy to suppress duplicate OS notifications.
     */
    fun recordLocalCopy(hash: String) {
        require(hash.isNotEmpty()) { "hash must not be empty." }
        synchronized(gate) {
            lastLocalHash = hash
            if (lastRemoteHash != hash) {
                lastRemoteHash = null
            }
        }
    }

    /**
     * Returns true if a local clipboard-changed event with the given hash should be ignored.
     */
    fun shouldIgnoreLocalChange(hash: String): Boolean {
        require(hash.isNotEmpty()) { "hash must not be empty." }
        synchronized(gate) {
            val nowMs = clockMs()
            val remoteHash = lastRemoteHash
            if (remoteHash != null) {
                if (nowMs <= suppressUntilMs) {
                    if (remoteHash == hash) {
                        return true
                    }
                } else {
                    lastRemoteHash = null
                }
            }
            return lastLocalHash != null && lastLocalHash == hash
        }
    }
}
