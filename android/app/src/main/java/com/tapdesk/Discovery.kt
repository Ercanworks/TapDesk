package com.tapdesk

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException

/** An agent found on the local network. */
data class FoundPc(val address: String, val port: Int, val name: String)

/**
 * Broadcasts "TAPDESK?" over UDP on the local network and collects agent replies ("TAPDESK!" + u16 port + computer name)
 * for [durationMs]. It does network I/O, so it must not be called on the main thread.
 */
fun searchLan(durationMs: Int = 1500, discoveryPort: Int = 47800): List<FoundPc> {
    val found = LinkedHashMap<String, FoundPc>()
    DatagramSocket().use { s ->
        s.broadcast = true
        val request = "TAPDESK?".toByteArray()
        // Besides the global broadcast address, each interface's own broadcast address is used (some networks drop 255.255.255.255).
        val targets = mutableSetOf<InetAddress>(InetAddress.getByName("255.255.255.255"))
        for (ni in NetworkInterface.getNetworkInterfaces()) {
            if (!ni.isUp || ni.isLoopback) continue
            for (a in ni.interfaceAddresses) if (a.address is Inet4Address) a.broadcast?.let { targets += it }
        }
        for (h in targets) runCatching { s.send(DatagramPacket(request, request.size, h, discoveryPort)) }
        val deadline = System.currentTimeMillis() + durationMs
        val buffer = ByteArray(512)
        while (true) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) break
            s.soTimeout = remaining.toInt()
            val p = DatagramPacket(buffer, buffer.size)
            try { s.receive(p) } catch (_: SocketTimeoutException) { break }
            val v = p.data.copyOfRange(p.offset, p.offset + p.length)
            if (v.size < 10 || String(v, 0, 8) != "TAPDESK!") continue
            val port = ((v[8].toInt() and 0xff) shl 8) or (v[9].toInt() and 0xff)
            if (port == 0) continue
            val address = p.address.hostAddress ?: continue
            found[address] = FoundPc(address, port, String(v, 10, v.size - 10))
        }
    }
    return found.values.toList()
}
