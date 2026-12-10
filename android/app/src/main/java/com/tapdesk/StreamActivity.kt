package com.tapdesk

import android.app.Activity
import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.tapdesk.ts.tsbridge.Tsbridge
import kotlin.concurrent.thread
import kotlin.math.abs

/** Görüntüyü gösteren, dokunmatik fare ve oyun tuşlarını PC'ye ileten ekran. */
class StreamActivity : Activity() {
    private var oturum: Oturum? = null
    private lateinit var kap: FrameLayout
    private lateinit var yuzey: SurfaceView
    private lateinit var kontroller: FrameLayout
    private lateinit var metinKutusu: EditText
    private lateinit var durumYazisi: TextView
    private var d = 1f
    private var hassasiyet = 1.5f
    private var videoG = 16
    private var videoY = 9
    private lateinit var bilgiYazisi: TextView
    private val ana = android.os.Handler(android.os.Looper.getMainLooper())

    // İstatistik sayaçları (ağ ve çözücü iş parçacıklarından artırılır, saniyede bir okunur)
    private val gelenKare = java.util.concurrent.atomic.AtomicInteger()
    private val gelenBayt = java.util.concurrent.atomic.AtomicLong()
    private val cizilenKare = java.util.concurrent.atomic.AtomicInteger()
    private val cozmeToplamUs = java.util.concurrent.atomic.AtomicLong()
    @Volatile private var rttMs = -1.0
    @Volatile private var atilan = 0L
    @Volatile private var cozucuAdi = ""
    @Volatile private var sonPong = System.nanoTime()
    private var oncekiAtilan = 0L

    // Kalite: tercih -1 ise otomatik; başlangıç basamağı ağ türüne göre seçilir.
    private val otomatik by lazy { getSharedPreferences("ayarlar", MODE_PRIVATE).getInt("kalite", -1) < 0 }
    private val denetleyici by lazy {
        val secim = getSharedPreferences("ayarlar", MODE_PRIVATE).getInt("kalite", -1)
        val mobil = mobilVeri()
        // Mobil veride otomatik kalite "Yüksek"in (10 Mbit) üstüne çıkmaz: 20 Mbit hattın sınırında kalıp
        // iki basamak arasında gidip gelir, her geçişte görüntü kısa süre takılır.
        KaliteDenetleyici(
            if (secim >= 0) secim.coerceAtMost(SEVIYELER.lastIndex) else if (mobil) 1 else 3,
            if (secim < 0 && mobil) 3 else SEVIYELER.lastIndex,
        )
    }

    private fun mobilVeri(): Boolean {
        val cm = getSystemService(android.net.ConnectivityManager::class.java)
        return cm.getNetworkCapabilities(cm.activeNetwork)
            ?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) == true
    }

    private val istatistik = object : Runnable {
        override fun run() {
            val b = oturum?.baglanti
            b?.ping()
            val yeniAtilan = atilan - oncekiAtilan
            oncekiAtilan = atilan
            val pongYasi = (System.nanoTime() - sonPong) / 1_000_000
            if (otomatik && b != null && oturum?.goruntuVar == true) {
                denetleyici.degerlendir(rttMs, yeniAtilan, pongYasi)?.let { b.kaliteIste(SEVIYELER[it]) }
            }
            val gk = gelenKare.getAndSet(0)
            val ck = cizilenKare.getAndSet(0)
            val mbit = gelenBayt.getAndSet(0) * 8 / 1e6
            val cozme = if (ck > 0) cozmeToplamUs.getAndSet(0) / ck / 1000.0 else 0.0
            bilgiYazisi.text = getString(
                R.string.istatistik,
                gk, ck, mbit, if (rttMs < 0) "-" else String.format(java.util.Locale.ROOT, "%.0f ms", rttMs), cozme, atilan,
                SEVIYELER[denetleyici.basamak].metin(this@StreamActivity), if (otomatik) getString(R.string.otomatik_ek) else "", cozucuAdi,
            )
            ana.postDelayed(this, 1000)
        }
    }

    private val baglanti get() = oturum?.baglanti

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        d = resources.displayMetrics.density
        hassasiyet = getSharedPreferences("ayarlar", MODE_PRIVATE).getFloat("hassasiyet", 1.5f)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.attributes.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES

        kap = FrameLayout(this).apply { setBackgroundColor(Renk.ZEMIN) }
        yuzey = SurfaceView(this)
        kap.addView(yuzey, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        kap.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> oraniUygula() }

        // Dokunmatik fare: görüntünün tamamı bir touchpad gibi çalışır.
        kap.addView(View(this).apply { setOnTouchListener(Dokunmatik()) }, FrameLayout.LayoutParams(-1, -1))

        kontroller = FrameLayout(this)
        kontroller.addView(solPanel(), FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START).apply { setMargins(m(16), 0, 0, m(16)) })
        kontroller.addView(sagPanel(), FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, m(16), m(16)) })
        kap.addView(kontroller, FrameLayout.LayoutParams(-1, -1))

        // İlk görüntü gelene kadar bağlantı aşamasını, hata olursa nedenini gösterir.
        durumYazisi = TextView(this).apply {
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Renk.YAZI)
            background = Renk.kutu(Renk.YUZEY, Renk.CIZGI, d)
            setPadding(m(20), m(14), m(20), m(14))
            maxWidth = m(480)
            text = getString(R.string.baglaniliyor)
        }
        kap.addView(durumYazisi, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

        bilgiYazisi = TextView(this).apply {
            textSize = 12f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(Renk.YAZI)
            setBackgroundColor(Renk.TUS)
            setPadding(m(8), m(6), m(8), m(6))
        }
        kap.addView(bilgiYazisi, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(m(12), m(12), 0, 0) })

        metinKutusu = EditText(this).apply {
            visibility = View.GONE
            hint = getString(R.string.metin_ipucu)
            textSize = 14f
            setTextColor(Renk.YAZI)
            setHintTextColor(Renk.YAZI_SOLUK)
            setSingleLine()
            imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            background = Renk.kutu(Renk.YUZEY, Renk.CIZGI, d)
            setPadding(m(10), m(8), m(10), m(8))
            setOnEditorActionListener { _, _, _ ->
                baglanti?.yazi(text.toString())
                text.clear()
                true
            }
        }
        kap.addView(metinKutusu, FrameLayout.LayoutParams(m(360), -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = m(12) })

        val ust = LinearLayout(this)
        ust.addView(dugme(getString(R.string.ekran)) { baglanti?.ekranDegistir() })
        // Bilgi kutusu ve tuş panelinin açık/kapalı durumu sonraki bağlantılar için hatırlanır.
        val tercih = getSharedPreferences("ayarlar", MODE_PRIVATE)
        fun goster(v: View, anahtar: String, varsayilan: Boolean) {
            v.visibility = if (tercih.getBoolean(anahtar, varsayilan)) View.VISIBLE else View.GONE
        }
        fun degistir(v: View, anahtar: String) {
            val acik = v.visibility != View.VISIBLE
            v.visibility = if (acik) View.VISIBLE else View.GONE
            tercih.edit().putBoolean(anahtar, acik).apply()
        }
        goster(bilgiYazisi, "bilgi_acik", false)
        goster(kontroller, "tuslar_acik", true)
        ust.addView(dugme(getString(R.string.bilgi)) { degistir(bilgiYazisi, "bilgi_acik") })
        ust.addView(dugme(getString(R.string.tuslar)) { degistir(kontroller, "tuslar_acik") })
        ust.addView(dugme(getString(R.string.klavye)) { klavyeyiDegistir() })
        ust.addView(dugme(getString(R.string.kes)) { finish() })
        kap.addView(ust, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { setMargins(0, m(12), m(12), 0) })

        setContentView(kap)
        window.insetsController?.let {
            it.hide(WindowInsets.Type.systemBars())
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        yuzey.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) {
                oturum = Oturum(h.surface).also { it.baslat() }
            }

            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, y: Int) {}

            override fun surfaceDestroyed(h: SurfaceHolder) {
                oturum?.durdur()
                oturum = null
            }
        })
    }

    private fun m(dp: Int) = (dp * d).toInt()

    private fun oraniUygula() {
        val g = kap.width
        val y = kap.height
        if (g == 0 || y == 0) return
        val (yg, yy) = if (g.toLong() * videoY > y.toLong() * videoG) Pair(y * videoG / videoY, y) else Pair(g, g * videoY / videoG)
        val lp = yuzey.layoutParams as FrameLayout.LayoutParams
        if (lp.width != yg || lp.height != yy) {
            lp.width = yg; lp.height = yy
            yuzey.layoutParams = lp
        }
    }

    private fun klavyeyiDegistir() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        if (metinKutusu.visibility == View.VISIBLE) {
            imm.hideSoftInputFromWindow(metinKutusu.windowToken, 0)
            metinKutusu.visibility = View.GONE
        } else {
            metinKutusu.visibility = View.VISIBLE
            metinKutusu.requestFocus()
            imm.showSoftInput(metinKutusu, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    override fun onResume() {
        super.onResume()
        ana.post(istatistik)
    }

    override fun onPause() {
        super.onPause()
        ana.removeCallbacks(istatistik)
    }

    /** null: durum yazısını gizler. */
    private fun durum(mesaj: String?) = runOnUiThread {
        durumYazisi.text = mesaj ?: ""
        durumYazisi.visibility = if (mesaj == null) View.GONE else View.VISIBLE
    }

    // ---- Tuşlar ----

    /** sc >= 0: klavye scancode'u; fare >= 0: fare düğmesi; ad boşsa boşluk. */
    private class T(val ad: String, val sc: Int = -1, val fare: Int = -1, val agirlik: Float = 1f)

    private fun tus(t: T, boy: Int): View {
        val lp = LinearLayout.LayoutParams(m((boy * t.agirlik).toInt()), m(boy)).apply { setMargins(m(3), m(3), m(3), m(3)) }
        if (t.ad.isEmpty()) return View(this).apply { layoutParams = lp }
        val normal = Renk.kutu(Renk.TUS, Renk.CIZGI, d)
        val basili = Renk.kutu(Renk.VURGU, Renk.VURGU, d)
        return TextView(this).apply {
            layoutParams = lp
            text = t.ad
            gravity = Gravity.CENTER
            textSize = 13f
            setTextColor(Renk.YAZI)
            background = normal
            // Gerçek klavye gibi: basılı tutulunca 500 ms sonra saniyede ~30 kez tekrar basma gönderir.
            val tekrar = object : Runnable {
                override fun run() {
                    baglanti?.tus(t.sc, true)
                    postDelayed(this, 33)
                }
            }
            setOnTouchListener { _, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        background = basili
                        if (t.sc >= 0) {
                            baglanti?.tus(t.sc, true)
                            postDelayed(tekrar, 500)
                        } else baglanti?.fareDugme(t.fare, true)
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        background = normal
                        removeCallbacks(tekrar)
                        if (t.sc >= 0) baglanti?.tus(t.sc, false) else baglanti?.fareDugme(t.fare, false)
                    }
                }
                true
            }
        }
    }

    private fun panel(boy: Int, vararg satirlar: List<T>) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        for (s in satirlar) addView(LinearLayout(this@StreamActivity).apply { s.forEach { addView(tus(it, boy)) } })
    }

    private fun solPanel() = panel(
        60,
        listOf(T(""), T("W", 0x11), T("")),
        listOf(T("A", 0x1E), T("S", 0x1F), T("D", 0x20)),
        listOf(T("Shift", 0x2A, agirlik = 1.5f), T("Ctrl", 0x1D, agirlik = 1.5f)),
    )

    private fun sagPanel() = panel(
        40,
        listOf(T("Esc", 0x01), T("Tab", 0x0F), T("1", 0x02), T("2", 0x03), T("3", 0x04), T("4", 0x05)),
        listOf(T("Q", 0x10), T("E", 0x12), T("R", 0x13), T("F", 0x21), T("Z", 0x2C), T(getString(R.string.tus_sil), 0x0E)),
        listOf(T("Alt", 0x38), T("Enter", 0x1C), T(getString(R.string.sol_tik), fare = 0, agirlik = 2f), T(getString(R.string.sag_tik), fare = 1, agirlik = 2f)),
        listOf(T("Space", 0x39, agirlik = 6.75f)),
    )

    private fun dugme(ad: String, tikla: () -> Unit) = TextView(this).apply {
        text = ad
        textSize = 13f
        setTextColor(Renk.YAZI)
        background = Renk.kutu(Renk.TUS, Renk.CIZGI, d)
        setPadding(m(14), m(8), m(14), m(8))
        layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginStart = m(8) }
        setOnClickListener { tikla() }
    }

    // ---- Dokunmatik fare ----

    /** Tek parmak: imleci kaydırır, dokunma sol tık. İki parmak: kaydırma tekerlek, dokunma sağ tık. */
    private inner class Dokunmatik : View.OnTouchListener {
        private var sonX = 0f
        private var sonY = 0f
        private var baslangic = 0L
        private var yol = 0f
        private var parmak = 0
        private var artikX = 0f
        private var artikY = 0f
        private var teker = 0f
        /** Dizüstü touchpad'i gibi: tek dokunuşun tıkı, ardından ikinci dokunuş gelip gelmediği anlaşılana kadar bekler. */
        private val bekleyenTik = Runnable { tikla(0) }
        private var tikBekliyor = false
        /** Bekleyen tık varken gelen ikinci dokunuş: hızlı bırakılırsa çift tık, basılı tutulursa sürükleme. */
        private var ikinci = false
        /** İkinci dokunuş basılı tutuldu ya da kaydırıldı: sol tuş basılı (metin seçme, sürükleme). */
        private var surukle = false
        private val surukleBaslat = Runnable { surukleyeGec() }

        private val zamanlayici = android.os.Handler(android.os.Looper.getMainLooper())

        /** Oyunlar fareyi karede bir okur; aynı anda basılıp bırakılan tuşu kaçırırlar. Bu yüzden tuş
         *  [TIK_SURESI_MS] basılı tutulur. `kez` = 2 çift tıktır. */
        private fun tikla(dg: Int, kez: Int = 1) {
            tikBekliyor = false
            for (i in 0 until kez) {
                val t = i * 2 * TIK_SURESI_MS
                zamanlayici.postDelayed({ baglanti?.fareDugme(dg, true) }, t)
                zamanlayici.postDelayed({ baglanti?.fareDugme(dg, false) }, t + TIK_SURESI_MS)
            }
        }

        private fun surukleyeGec() {
            if (ikinci && !surukle) {
                surukle = true
                baglanti?.fareDugme(0, true)
            }
        }

        private fun ortY(e: MotionEvent, haric: Int = -1): Float {
            var t = 0f
            var n = 0
            for (i in 0 until e.pointerCount) if (i != haric) { t += e.getY(i); n++ }
            return if (n == 0) 0f else t / n
        }

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    sonX = e.x; sonY = e.y; baslangic = e.eventTime; yol = 0f; parmak = 1; teker = 0f
                    artikX = 0f; artikY = 0f
                    surukle = false
                    ikinci = tikBekliyor
                    if (ikinci) {
                        v.removeCallbacks(bekleyenTik)
                        tikBekliyor = false
                        v.postDelayed(surukleBaslat, CIFT_DOKUNMA_MS)
                    }
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (ikinci && !surukle) { v.removeCallbacks(surukleBaslat); ikinci = false }
                    parmak = maxOf(parmak, e.pointerCount)
                    sonY = ortY(e)
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    val kalan = if (e.actionIndex == 0) 1 else 0
                    sonX = e.getX(kalan)
                    sonY = if (e.pointerCount > 2) ortY(e, e.actionIndex) else e.getY(kalan)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (e.pointerCount == 1 && parmak == 1) {
                        val dx = e.x - sonX
                        val dy = e.y - sonY
                        sonX = e.x; sonY = e.y
                        yol += abs(dx) + abs(dy)
                        artikX += dx * hassasiyet
                        artikY += dy * hassasiyet
                        val ix = artikX.toInt()
                        val iy = artikY.toInt()
                        // Dokunurken parmağın titremesi imleci kaydırmasın: yoksa iki dokunuş arasında imleç
                        // birkaç piksel kayar ve Windows bunu çift tık saymaz. Hareket eşiği aşınca birikenle gönderilir.
                        if (yol >= KAYMA_ESIGI * d) surukleyeGec()
                        if (yol >= KAYMA_ESIGI * d && (ix != 0 || iy != 0)) {
                            artikX -= ix; artikY -= iy
                            baglanti?.fareHareket(ix, iy)
                        }
                    } else if (e.pointerCount >= 2) {
                        val y = ortY(e)
                        val dy = y - sonY
                        sonY = y
                        yol += abs(dy)
                        teker += dy
                        val adim = 40 * d
                        while (abs(teker) >= adim) {
                            baglanti?.tekerlek(if (teker > 0) 120 else -120)
                            teker -= if (teker > 0) adim else -adim
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.removeCallbacks(surukleBaslat)
                    val kisa = e.actionMasked == MotionEvent.ACTION_UP && e.eventTime - baslangic < 250 && yol < 20 * d
                    when {
                        surukle -> baglanti?.fareDugme(0, false) // sürükleme biter
                        ikinci -> if (kisa) tikla(0, 2) // hızlı ikinci dokunuş: çift tık
                        kisa && parmak >= 2 -> tikla(1)
                        kisa -> { tikBekliyor = true; v.postDelayed(bekleyenTik, CIFT_DOKUNMA_MS) }
                    }
                    surukle = false
                    ikinci = false
                }
            }
            return true
        }
    }

    // ---- Ağ ve görüntü çözme ----

    private inner class Oturum(private val surface: Surface) {
        @Volatile private var calisiyor = true
        @Volatile var baglanti: Baglanti? = null
        private var codec: MediaCodec? = null
        @Volatile var goruntuVar = false
        private var sonYapilandirma = ByteArray(0)

        @Synchronized
        private fun codecKapat() {
            codec?.let {
                try {
                    it.stop()
                } catch (_: IllegalStateException) {
                }
                it.release()
            }
            codec = null
        }

        fun baslat() = thread(name = "akis") {
            try {
                val t = getSharedPreferences("ayarlar", MODE_PRIVATE)
                // "Ağda ara" ile seçilen PC adres, port ve şifreyi intent ile verir; kayıtlı ayarlar değişmez.
                val ek = intent
                val adres = ek.getStringExtra("adres") ?: t.getString("adres", "")!!
                val port = ek.getIntExtra("port", t.getInt("port", 47800))
                val sifre = ek.getStringExtra("sifre") ?: t.getString("sifre", "")!!
                // Gömülü Tailscale: bağlantı tailnet'e açılan yerel tünel üzerinden gider.
                val ts = ek.getBooleanExtra("tailscale", t.getBoolean("tailscale", false))
                val sv = SEVIYELER[denetleyici.basamak]
                val bit = sv.bitrate
                val fps = sv.fps
                val yuk = sv.yukseklik
                durum(getString(if (ts) R.string.baglaniliyor_ts else R.string.baglaniliyor_adres, adres))
                val b = try {
                    val b = if (ts) Baglanti("127.0.0.1", Tsbridge.tunel("$adres:$port").toInt(), sifre, bit, fps, yuk)
                    else Baglanti(adres, port, sifre, bit, fps, yuk)
                    baglanti = b
                    b.ac()
                    b
                } catch (e: Exception) {
                    val neden = e.message ?: e.javaClass.simpleName
                    throw Exception(
                        if (e is SifreHatasi) getString(R.string.sifre_hatali)
                        else getString(R.string.ulasilamadi, adres, port, neden)
                    )
                }
                durum(getString(R.string.goruntu_bekleniyor))
                val g = b.giris
                while (calisiyor) {
                    val tur = g.readUnsignedByte()
                    val n = g.readInt()
                    val veri = ByteArray(n)
                    g.readFully(veri)
                    if (tur == 4) {
                        val bb = java.nio.ByteBuffer.wrap(veri)
                        sonPong = System.nanoTime()
                        rttMs = (sonPong - bb.getLong()) / 1e6
                        atilan = bb.getInt().toLong() and 0xffffffffL
                        continue
                    }
                    gelenKare.incrementAndGet()
                    gelenBayt.addAndGet(n.toLong() + 5)
                    if (tur == 1) {
                        // Kalite değişince PC yeni yapılandırma gönderir; çözücü baştan kurulur (çözünürlük değişebilir).
                        if (codec != null && !veri.contentEquals(sonYapilandirma)) codecKapat()
                        sonYapilandirma = veri
                    }
                    if (codec == null) {
                        if (tur != 1) continue
                        codec = codecBaslat()
                    }
                    val c = codec!!
                    var i: Int
                    do i = c.dequeueInputBuffer(50_000) while (i < 0 && calisiyor)
                    if (i < 0) break
                    c.getInputBuffer(i)!!.apply { clear(); put(veri) }
                    val bayrak = when (tur) {
                        1 -> MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                        2 -> MediaCodec.BUFFER_FLAG_KEY_FRAME
                        else -> 0
                    }
                    c.queueInputBuffer(i, 0, n, System.nanoTime() / 1000, bayrak)
                }
            } catch (e: Exception) {
                if (calisiyor) durum(if (goruntuVar) getString(R.string.baglanti_kesildi, e.message ?: e.javaClass.simpleName) else e.message ?: e.javaClass.simpleName)
            } finally {
                durdur()
            }
        }

        private fun codecBaslat(): MediaCodec {
            val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1920, 1080).apply {
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4 shl 20)
                // Üreticiye özel düşük gecikme anahtarları (Moonlight da kullanır); tanımayan çözücü yok sayar.
                setInteger("vendor.rtc-ext-dec-low-latency.enable", 1) // Samsung Exynos
                setInteger("vendor.qti-ext-dec-picture-order.enable", 1) // Qualcomm
                setInteger("vendor.qti-ext-dec-low-latency.enable", 1)
                setInteger("vendor.low-latency.enable", 1)
            }
            val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            val dusukGecikme = c.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                .isFeatureSupported(android.media.MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
            cozucuAdi = "${c.name}${if (dusukGecikme) getString(R.string.dusuk_gecikme) else ""}"
            c.configure(f, surface, null, 0)
            c.start()
            thread(name = "cikis") {
                val bilgi = MediaCodec.BufferInfo()
                try {
                    while (calisiyor) {
                        val i = c.dequeueOutputBuffer(bilgi, 50_000)
                        if (i >= 0) {
                            c.releaseOutputBuffer(i, true)
                            cizilenKare.incrementAndGet()
                            cozmeToplamUs.addAndGet(System.nanoTime() / 1000 - bilgi.presentationTimeUs)
                            if (!goruntuVar) {
                                goruntuVar = true
                                durum(null)
                            }
                        }
                        else if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) boyutGuncelle(c.outputFormat)
                    }
                } catch (_: IllegalStateException) {
                }
            }
            return c
        }

        private fun boyutGuncelle(f: MediaFormat) {
            val g = if (f.containsKey("crop-right")) f.getInteger("crop-right") - f.getInteger("crop-left") + 1 else f.getInteger(MediaFormat.KEY_WIDTH)
            val y = if (f.containsKey("crop-bottom")) f.getInteger("crop-bottom") - f.getInteger("crop-top") + 1 else f.getInteger(MediaFormat.KEY_HEIGHT)
            runOnUiThread {
                videoG = g; videoY = y
                oraniUygula()
            }
        }

        @Synchronized
        fun durdur() {
            if (!calisiyor) return
            calisiyor = false
            baglanti?.kapat()
            codecKapat()
        }
    }
}

/** Dokunmatik farede imlecin kıpırdamaya başlaması için gereken en az parmak yolu (dp). */
private const val KAYMA_ESIGI = 6f

/** Tek dokunuşun tıkı, ikinci dokunuş için bu kadar bekler; ikinci dokunuş bu kadar basılı tutulursa sürükleme başlar (ms). */
private const val CIFT_DOKUNMA_MS = 200L

/** Dokunmatik fareden gelen tıkta tuşun basılı kaldığı süre (ms). */
private const val TIK_SURESI_MS = 40L
