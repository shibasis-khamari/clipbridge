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
    fun hasTailscaleInterface(): Boolean {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return false
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) {
                    continue
                }
                val addresses = nif.inetAddresses
                while (addresses.hasMoreElements()) {
                    val addr = addresses.nextElement()
                    if (addr is Inet4Address && isTailscaleIpv4(addr.address)) {
                        return true
                    }
                }
            }
            false
        } catch (_: Exception) {
            false
        }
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
}
