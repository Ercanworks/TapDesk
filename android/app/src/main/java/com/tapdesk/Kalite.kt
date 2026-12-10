package com.tapdesk

/** yukseklik 0: PC ekranının kendi çözünürlüğü. */
data class Seviye(val adId: Int, val bitrate: Int, val fps: Int, val yukseklik: Int) {
    fun metin(c: android.content.Context) = c.getString(
        R.string.seviye_metin, c.getString(adId), bitrate,
        if (yukseklik == 0) c.getString(R.string.tam) else "${yukseklik}p", fps,
    )
}

/** Düşükten yükseğe kalite basamakları. Tercihlerde "kalite" = -1 otomatik, aksi halde basamak sırası. */
val SEVIYELER = listOf(
    Seviye(R.string.seviye_dusuk, 2, 30, 720),
    Seviye(R.string.seviye_orta, 4, 30, 720),
    Seviye(R.string.seviye_iyi, 6, 60, 720),
    Seviye(R.string.seviye_yuksek, 10, 60, 0),
    Seviye(R.string.seviye_en_yuksek, 20, 60, 0),
)

/**
 * Otomatik kalite: saniyede bir ölçümlerle çağrılır, basamak değişmesi gerekiyorsa yeni basamağı döndürür.
 * Kötü belirti: PC'nin kare atması, ping'in taban değerin 80 ms üstüne çıkması ya da ping cevabının
 * 1,5 sn'den uzun gecikmesi (ping görüntü kuyruğundan geçtiği için kuyruk birikmesini de gösterir).
 * İki saniye üst üste kötüyse bir basamak iner; uzun süre iyiyse bir basamak çıkar. Çıktıktan sonra
 * tekrar inmek zorunda kalırsa bir sonraki deneme için bekleme süresi ikiye katlanır.
 */
/** `tavan`: otomatik kalitenin çıkabileceği en yüksek basamak. */
class KaliteDenetleyici(var basamak: Int, private val tavan: Int = SEVIYELER.lastIndex) {
    private val rttGecmis = ArrayDeque<Double>()
    private var kotu = 0
    private var iyi = 0
    private var degisimdenBeri = 0
    private var cikmaBeklemesi = 8

    fun degerlendir(rttMs: Double, yeniAtilan: Long, pongYasiMs: Long): Int? {
        degisimdenBeri++
        if (rttMs >= 0) {
            rttGecmis.addLast(rttMs)
            if (rttGecmis.size > 30) rttGecmis.removeFirst()
        }
        // Değişimden sonraki ilk saniyeler (kodlayıcı yeniden başlıyor) değerlendirilmez.
        if (degisimdenBeri < 4) return null
        val taban = rttGecmis.minOrNull() ?: rttMs
        val sorunlu = yeniAtilan > 0 || pongYasiMs > 1500 || (rttMs >= 0 && rttMs > taban + 80)
        if (sorunlu) { kotu++; iyi = 0 } else { iyi++; kotu = 0 }
        return when {
            kotu >= 2 && basamak > 0 -> {
                cikmaBeklemesi = (cikmaBeklemesi * 2).coerceAtMost(64)
                degistir(basamak - 1)
            }
            iyi >= cikmaBeklemesi && basamak < tavan -> degistir(basamak + 1)
            else -> null
        }
    }

    private fun degistir(yeni: Int): Int {
        basamak = yeni
        kotu = 0
        iyi = 0
        degisimdenBeri = 0
        return yeni
    }
}
