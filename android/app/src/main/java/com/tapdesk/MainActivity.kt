package com.tapdesk

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.tapdesk.ts.tsbridge.Tsbridge
import java.io.File
import java.util.concurrent.Executors

/** Bağlantı bilgilerinin girildiği ekran. */
class MainActivity : Activity() {
    private val arkaPlan = Executors.newSingleThreadExecutor()
    private val ana = Handler(Looper.getMainLooper())
    private lateinit var tsSecim: CheckBox
    private lateinit var tsDurum: TextView
    private lateinit var girisDugme: TextView
    private var girisAdresi = ""
    @Volatile private var tsHazir = false

    private val durumSorgu = object : Runnable {
        override fun run() {
            if (tsSecim.isChecked) arkaPlan.execute { durumGuncelle() }
            ana.postDelayed(this, 1500)
        }
    }

    override fun onResume() {
        super.onResume()
        ana.post(durumSorgu)
    }

    override fun onPause() {
        super.onPause()
        ana.removeCallbacks(durumSorgu)
    }

    /** Arka planda çalışır: gerekirse gömülü Tailscale'i başlatır, durumu ekrana yazar. */
    private fun durumGuncelle() {
        val (metin, adres) = try {
            Tsbridge.baslat(File(filesDir, "tailscale").path, "tapdesk-phone")
            val d = Tsbridge.durum()
            val durum = d.substringBefore(' ')
            val url = if (d.contains(' ')) d.substringAfter(' ') else ""
            tsHazir = durum == "Running"
            Pair(when (durum) {
                "Running" -> "Tailscale: bağlı"
                "NeedsLogin" -> if (url.isEmpty()) "Tailscale: giriş adresi bekleniyor" else "Tailscale: giriş gerekiyor"
                "NeedsMachineAuth" -> "Tailscale: yönetici panelinde cihaz onayı bekleniyor"
                "Error" -> "Tailscale hatası: $url"
                else -> "Tailscale: başlatılıyor"
            }, if (durum == "NeedsLogin") url else "")
        } catch (e: Exception) {
            tsHazir = false
            Pair("Tailscale başlatılamadı: ${e.message}", "")
        }
        runOnUiThread {
            tsDurum.text = metin
            girisAdresi = adres
            girisDugme.visibility = if (adres.isEmpty()) View.GONE else View.VISIBLE
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val tercih = getSharedPreferences("ayarlar", MODE_PRIVATE)
        val d = resources.displayMetrics.density

        val kok = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((24 * d).toInt(), (48 * d).toInt(), (24 * d).toInt(), (24 * d).toInt())
        }
        kok.addView(TextView(this).apply {
            text = "TapDesk"
            textSize = 20f
            setTextColor(Renk.YAZI)
            setPadding(0, 0, 0, (24 * d).toInt())
        })

        fun alan(etiket: String, deger: String, tur: Int): EditText {
            kok.addView(TextView(this).apply {
                text = etiket
                textSize = 13f
                setTextColor(Renk.YAZI_SOLUK)
            })
            val e = EditText(this).apply {
                setText(deger)
                inputType = tur
                textSize = 15f
                setTextColor(Renk.YAZI)
                setSingleLine()
                background = Renk.kutu(Renk.YUZEY, Renk.CIZGI, d)
                setPadding((12 * d).toInt(), (10 * d).toInt(), (12 * d).toInt(), (10 * d).toInt())
            }
            kok.addView(e, LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = (6 * d).toInt(); bottomMargin = (16 * d).toInt()
            })
            return e
        }

        val adres = alan("PC adresi (Tailscale IP ya da ad)", tercih.getString("adres", "")!!, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        val port = alan("Port", tercih.getInt("port", 47800).toString(), InputType.TYPE_CLASS_NUMBER)
        val sifre = alan("Şifre", tercih.getString("sifre", "")!!, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val hassasiyet = alan("Fare hassasiyeti", tercih.getFloat("hassasiyet", 1.5f).toString(), InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)

        // Kalite: tek dokunuşla kaydedilir. Otomatik, bağlantı durumuna göre basamak seçer.
        kok.addView(TextView(this).apply {
            text = "Kalite"
            textSize = 13f
            setTextColor(Renk.YAZI_SOLUK)
        })
        val kaliteAciklama = TextView(this).apply {
            textSize = 12f
            setTextColor(Renk.YAZI_SOLUK)
            setPadding(0, 0, 0, (16 * d).toInt())
        }
        val secenekler = listOf("Otomatik" to -1) + SEVIYELER.mapIndexed { i, s -> s.ad to i }
        val dugmeler = secenekler.map { (ad, deger) ->
            TextView(this).apply {
                text = ad
                textSize = 14f
                gravity = Gravity.CENTER
                setTextColor(Renk.YAZI)
                setPadding(0, (9 * d).toInt(), 0, (9 * d).toInt())
                tag = deger
            }
        }
        fun kaliteSec(secili: Int) {
            dugmeler.forEach {
                it.background = if (it.tag == secili) Renk.kutu(Renk.VURGU, Renk.VURGU, d) else Renk.kutu(Renk.YUZEY, Renk.CIZGI, d)
            }
            kaliteAciklama.text = if (secili < 0) "Bağlantı durumuna göre otomatik ayarlanır." else SEVIYELER[secili].toString()
        }
        dugmeler.chunked(3).forEach { grup ->
            val satir = LinearLayout(this)
            grup.forEach { b ->
                b.setOnClickListener {
                    tercih.edit().putInt("kalite", b.tag as Int).apply()
                    kaliteSec(b.tag as Int)
                }
                satir.addView(b, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = (6 * d).toInt() })
            }
            kok.addView(satir, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (6 * d).toInt() })
        }
        kok.addView(kaliteAciklama, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (6 * d).toInt() })
        kaliteSec(tercih.getInt("kalite", -1).coerceAtMost(SEVIYELER.lastIndex))

        tsSecim = CheckBox(this).apply {
            text = "Gömülü Tailscale ile bağlan (Tailscale uygulaması gerekmez)"
            textSize = 14f
            setTextColor(Renk.YAZI)
            buttonTintList = android.content.res.ColorStateList.valueOf(Renk.VURGU)
            isChecked = tercih.getBoolean("tailscale", false)
            setOnCheckedChangeListener { _, acik ->
                tercih.edit().putBoolean("tailscale", acik).apply()
                tsDurum.visibility = if (acik) View.VISIBLE else View.GONE
                if (!acik) girisDugme.visibility = View.GONE
            }
        }
        kok.addView(tsSecim)
        tsDurum = TextView(this).apply {
            textSize = 13f
            setTextColor(Renk.YAZI_SOLUK)
            text = "Tailscale: başlatılıyor"
            visibility = if (tsSecim.isChecked) View.VISIBLE else View.GONE
            setPadding(0, (4 * d).toInt(), 0, (8 * d).toInt())
        }
        kok.addView(tsDurum)
        girisDugme = TextView(this).apply {
            text = "Tailscale hesabıyla giriş yap"
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Renk.YAZI)
            background = Renk.kutu(Renk.YUZEY, Renk.CIZGI, d)
            setPadding(0, (10 * d).toInt(), 0, (10 * d).toInt())
            visibility = View.GONE
            setOnClickListener { if (girisAdresi.isNotEmpty()) startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(girisAdresi))) }
        }
        kok.addView(girisDugme, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = (12 * d).toInt() })

        val hata = TextView(this).apply { setTextColor(Color.rgb(0xe5, 0x48, 0x4d)); textSize = 13f }
        kok.addView(hata)

        kok.addView(TextView(this).apply {
            text = "Bağlan"
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = Renk.kutu(Renk.VURGU, Renk.VURGU, d)
            setPadding(0, (12 * d).toInt(), 0, (12 * d).toInt())
            setOnClickListener {
                val p = port.text.toString().toIntOrNull()
                val h = hassasiyet.text.toString().replace(',', '.').toFloatOrNull()
                val a = adres.text.toString().trim()
                when {
                    a.isEmpty() -> hata.text = "Adres boş olamaz."
                    p == null || p !in 1..65535 -> hata.text = "Port geçersiz."
                    h == null || h <= 0f -> hata.text = "Hassasiyet geçersiz."
                    tsSecim.isChecked && !tsHazir -> hata.text = "Tailscale henüz bağlı değil."
                    else -> {
                        hata.text = ""
                        tercih.edit().putString("adres", a).putInt("port", p)
                            .putString("sifre", sifre.text.toString()).putFloat("hassasiyet", h).apply()
                        startActivity(Intent(this@MainActivity, StreamActivity::class.java))
                    }
                }
            }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (8 * d).toInt() })

        setContentView(ScrollView(this).apply {
            setBackgroundColor(Renk.ZEMIN)
            addView(kok)
        })
    }
}
