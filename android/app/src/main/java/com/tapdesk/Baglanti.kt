package com.tapdesk

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors

/**
 * PC ajanıyla TCP bağlantısı. Girdi mesajları tek bir yazıcı iş parçacığından sırayla gider.
 * bitrate: Mbit/s, fps, yukseklik: 0 = PC ekranının kendi çözünürlüğü.
 */
class Baglanti(
    private val adres: String,
    private val port: Int,
    private val sifre: String,
    private val bitrate: Int,
    private val fps: Int,
    private val yukseklik: Int,
) {
    private val soket = Socket()
    private val yazici = Executors.newSingleThreadExecutor()
    lateinit var giris: DataInputStream
        private set
    private lateinit var cikis: DataOutputStream

    fun ac() {
        soket.connect(InetSocketAddress(adres, port), 5000)
        soket.tcpNoDelay = true
        giris = DataInputStream(BufferedInputStream(soket.getInputStream(), 1 shl 16))
        cikis = DataOutputStream(BufferedOutputStream(soket.getOutputStream()))
        val s = sifre.toByteArray()
        cikis.write("UZM2".toByteArray())
        cikis.writeByte(s.size)
        cikis.write(s)
        cikis.writeByte(bitrate)
        cikis.writeByte(fps)
        cikis.writeShort(yukseklik)
        cikis.flush()
        if (giris.readUnsignedByte() != 1) throw SifreHatasi()
    }

    private fun gonder(yaz: DataOutputStream.() -> Unit) {
        // Bağlantı kurulmadan (ac() bitmeden) gelen mesajlar atlanır.
        if (yazici.isShutdown || !::cikis.isInitialized) return
        yazici.execute {
            try {
                cikis.yaz()
                cikis.flush()
            } catch (_: IOException) {
            }
        }
    }

    /** sc: set-1 scancode; genişletilmiş tuşlar 0xE0xx. */
    fun tus(sc: Int, basili: Boolean) = gonder { writeByte(1); writeShort(sc); writeByte(if (basili) 1 else 0) }

    fun fareHareket(dx: Int, dy: Int) = gonder {
        writeByte(2); writeShort(dx.coerceIn(-32768, 32767)); writeShort(dy.coerceIn(-32768, 32767))
    }

    /** dugme: 0 sol, 1 sağ, 2 orta */
    fun fareDugme(dugme: Int, basili: Boolean) = gonder { writeByte(3); writeByte(dugme); writeByte(if (basili) 1 else 0) }

    fun tekerlek(miktar: Int) = gonder { writeByte(4); writeShort(miktar) }

    /** Gidiş-dönüş süresi ölçümü: PC bu zaman damgasını görüntü kuyruğu üzerinden geri yollar. */
    fun ping() = gonder { writeByte(6); writeLong(System.nanoTime()) }

    /** Çalışırken kalite değişikliği: PC kodlayıcıyı bu ayarlarla yeniden başlatır. */
    /** PC'de sıradaki ekrana geçer (birden fazla ekran varsa). */
    fun ekranDegistir() = gonder { writeByte(8) }

    fun kaliteIste(s: Seviye) = gonder { writeByte(7); writeByte(s.bitrate); writeByte(s.fps); writeShort(s.yukseklik) }

    fun yazi(metin: String) {
        val b = metin.toByteArray()
        if (b.isEmpty() || b.size > 65535) return
        gonder { writeByte(5); writeShort(b.size); write(b) }
    }

    fun kapat() {
        yazici.shutdown()
        try {
            soket.close()
        } catch (_: IOException) {
        }
    }
}

class SifreHatasi : IOException("wrong password")
