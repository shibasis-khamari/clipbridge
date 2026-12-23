package com.clipbridge.app

import com.clipbridge.app.core.EchoSuppressor
import com.clipbridge.app.core.TextClassifier
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EchoSuppressorTest {

    @Test
    fun remoteWriteSuppressesMatchingHashWithinWindowAndAllowsAfterExpiry() {
        var nowMs = 10_000L
        val suppressor = EchoSuppressor(clockMs = { nowMs }, suppressWindowMs = 2000L)
        val hash = TextClassifier.computeHash("hello")

        suppressor.recordRemoteWrite(hash)
        assertTrue(suppressor.shouldIgnoreLocalChange(hash))

        nowMs += 1999L
        assertTrue(suppressor.shouldIgnoreLocalChange(hash))

        nowMs += 2L // +2001 ms total
        assertFalse(suppressor.shouldIgnoreLocalChange(hash))
    }

    @Test
    fun remoteWriteOtpDoesNotSuppressDifferentTextShortlyAfter() {
        var nowMs = 50_000L
        val suppressor = EchoSuppressor(clockMs = { nowMs }, suppressWindowMs = 2000L)
        val otpHash = TextClassifier.computeHash("482910")
        val textHash = TextClassifier.computeHash("hello")

        suppressor.recordRemoteWrite(otpHash)

        nowMs += 200L
        assertFalse(suppressor.shouldIgnoreLocalChange(textHash))
        assertTrue(suppressor.shouldIgnoreLocalChange(otpHash))
    }

    @Test
    fun recordLocalCopySuppressesDuplicateButClearsOnRemoteWrite() {
        var nowMs = 100_000L
        val suppressor = EchoSuppressor(clockMs = { nowMs }, suppressWindowMs = 2000L)
        val hashA = TextClassifier.computeHash("alpha")
        val hashB = TextClassifier.computeHash("beta")

        assertFalse(suppressor.shouldIgnoreLocalChange(hashA))
        suppressor.recordLocalCopy(hashA)
        assertTrue(suppressor.shouldIgnoreLocalChange(hashA))

        assertFalse(suppressor.shouldIgnoreLocalChange(hashB))
        suppressor.recordLocalCopy(hashB)

        suppressor.recordRemoteWrite(hashA)
        nowMs += 3000L
        assertFalse(suppressor.shouldIgnoreLocalChange(hashB))
        assertFalse(suppressor.shouldIgnoreLocalChange(hashA))
    }
}
