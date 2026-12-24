package com.clipbridge.app.service

import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Detects whether an active non-loopback network interface carries a Tailscale CGNAT IPv4
 * address in `100.64.0.0/10` (`100.64.0.0` .. `100.127.255.255`).
 */
object TailscaleDetector {
    /**
     * Returns true if any up, non-loopback interface currently holds a Tailscale IPv4 address.
     */
    fun hasTailscaleInterface(): Boolean = getLocalTailscaleIpv4() != null

    /**
     * Returns the first active local Tailscale IPv4 address (`100.64.0.0/10`), or null if none is up.
     */
    fun getLocalTailscaleIpv4(): String? {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) {
                    continue
                }
                val addresses = nif.inetAddresses
                while (addresses.hasMoreElements()) {
                    val addr = addresses.nextElement()
                    if (addr is Inet4Address && isTailscaleIpv4(addr.address)) {
                        return addr.hostAddress
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Parses a strict dotted-quad IPv4 literal (no DNS resolution) and returns true only if it
     * falls inside Tailscale's `100.64.0.0/10` CGNAT range.
     */
    fun isTailscaleIpv4Literal(host: String): Boolean {
        val bytes = parseStrictIpv4Bytes(host) ?: return false
        return isTailscaleIpv4(bytes)
    }

    /**
     * Checks whether raw IPv4 address bytes fall inside RFC 6598 / Tailscale `100.64.0.0/10`.
     */
    internal fun isTailscaleIpv4(addressBytes: ByteArray): Boolean {
        if (addressBytes.size != 4) {
            return false
        }
        val firstOctet = addressBytes[0].toInt() and 0xFF
        val secondOctet = addressBytes[1].toInt() and 0xFF
        return firstOctet == 100 && secondOctet in 64..127
    }

    private fun parseStrictIpv4Bytes(literal: String): ByteArray? {
        if (literal.isEmpty()) {
            return null
        }
        val parts = literal.split('.')
        if (parts.size != 4) {
            return null
        }
        val bytes = ByteArray(4)
        for (i in 0 until 4) {
            val part = parts[i]
            if (part.isEmpty() || part.length > 3) {
                return null
            }
            if (part.length > 1 && part[0] == '0') {
                return null
            }
            var value = 0
            for (ch in part) {
                if (ch !in '0'..'9') {
                    return null
                }
                value = value * 10 + (ch - '0')
            }
            if (value !in 0..255) {
                return null
            }
            bytes[i] = value.toByte()
        }
        return bytes
    }
}
