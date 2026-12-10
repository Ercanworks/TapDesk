package com.tapdesk

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException

/** Yerel ağda bulunan ajan. */
data class BulunanPc(val adres: String, val port: Int, val ad: String)

/**
 * Yerel ağa UDP yayını ("TAPDESK?") gönderir, ajanların cevaplarını ("TAPDESK!" + u16 port + bilgisayar adı)
 * [sureMs] boyunca toplar. Ağ işlemi olduğu için ana iş parçacığında çağrılmaz.
 */
fun agdaAra(sureMs: Int = 1500, kesifPortu: Int = 47800): List<BulunanPc> {
    val bulunan = LinkedHashMap<String, BulunanPc>()
    DatagramSocket().use { s ->
        s.broadcast = true
        val istek = "TAPDESK?".toByteArray()
        // Genel yayın adresine ek olarak her arayüzün kendi yayın adresine de gönderilir (bazı ağlar 255.255.255.255'i iletmez).
        val hedefler = mutableSetOf<InetAddress>(InetAddress.getByName("255.255.255.255"))
        for (ni in NetworkInterface.getNetworkInterfaces()) {
            if (!ni.isUp || ni.isLoopback) continue
            for (a in ni.interfaceAddresses) if (a.address is Inet4Address) a.broadcast?.let { hedefler += it }
        }
        for (h in hedefler) runCatching { s.send(DatagramPacket(istek, istek.size, h, kesifPortu)) }
        val bitis = System.currentTimeMillis() + sureMs
        val tampon = ByteArray(512)
        while (true) {
            val kalan = bitis - System.currentTimeMillis()
            if (kalan <= 0) break
            s.soTimeout = kalan.toInt()
            val p = DatagramPacket(tampon, tampon.size)
            try { s.receive(p) } catch (_: SocketTimeoutException) { break }
            val v = p.data.copyOfRange(p.offset, p.offset + p.length)
            if (v.size < 10 || String(v, 0, 8) != "TAPDESK!") continue
            val port = ((v[8].toInt() and 0xff) shl 8) or (v[9].toInt() and 0xff)
            if (port == 0) continue
            val adres = p.address.hostAddress ?: continue
            bulunan[adres] = BulunanPc(adres, port, String(v, 10, v.size - 10))
        }
    }
    return bulunan.values.toList()
}
