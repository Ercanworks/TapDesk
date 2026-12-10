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

/** Screen where the connection details are entered. */
class MainActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var tsCheck: CheckBox
    private lateinit var tsStatus: TextView
    private lateinit var loginButton: TextView
    private var loginUrl = ""
    @Volatile private var tsReady = false

    private val statusPoll = object : Runnable {
        override fun run() {
            if (tsCheck.isChecked) worker.execute { refreshStatus() }
            main.postDelayed(this, 1500)
        }
    }

    override fun onResume() {
        super.onResume()
        main.post(statusPoll)
    }

    override fun onPause() {
        super.onPause()
        main.removeCallbacks(statusPoll)
    }

    /** Runs in the background: starts embedded Tailscale if needed and shows its status. */
    private fun refreshStatus() {
        val (message, address) = try {
            Tsbridge.start(File(filesDir, "tailscale").path, "tapdesk-phone")
            val d = Tsbridge.status()
            val status = d.substringBefore(' ')
            val url = if (d.contains(' ')) d.substringAfter(' ') else ""
            tsReady = status == "Running"
            Pair(when (status) {
                "Running" -> getString(R.string.ts_connected)
                "NeedsLogin" -> getString(if (url.isEmpty()) R.string.ts_login_waiting else R.string.ts_login_needed)
                "NeedsMachineAuth" -> getString(R.string.ts_approval)
                "Error" -> getString(R.string.ts_error, url)
                else -> getString(R.string.ts_starting)
            }, if (status == "NeedsLogin") url else "")
        } catch (e: Exception) {
            tsReady = false
            Pair(getString(R.string.ts_failed, e.message), "")
        }
        runOnUiThread {
            tsStatus.text = message
            loginUrl = address
            loginButton.visibility = if (address.isEmpty()) View.GONE else View.VISIBLE
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("settings", MODE_PRIVATE)
        val d = resources.displayMetrics.density

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((24 * d).toInt(), (48 * d).toInt(), (24 * d).toInt(), (24 * d).toInt())
        }
        root.addView(TextView(this).apply {
            text = "TapDesk"
            textSize = 20f
            setTextColor(Colors.TEXT)
            setPadding(0, 0, 0, (24 * d).toInt())
        })

        fun field(label: String, value: String, kind: Int): EditText {
            root.addView(TextView(this).apply {
                text = label
                textSize = 13f
                setTextColor(Colors.TEXT_DIM)
            })
            val e = EditText(this).apply {
                setText(value)
                inputType = kind
                textSize = 15f
                setTextColor(Colors.TEXT)
                setSingleLine()
                // setSingleLine resets the input type's masking; turn it back on for the password field.
                if (kind and InputType.TYPE_MASK_VARIATION == InputType.TYPE_TEXT_VARIATION_PASSWORD)
                    transformationMethod = android.text.method.PasswordTransformationMethod.getInstance()
                background = Colors.box(Colors.SURFACE, Colors.LINE, d)
                setPadding((12 * d).toInt(), (10 * d).toInt(), (12 * d).toInt(), (10 * d).toInt())
            }
            root.addView(e, LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = (6 * d).toInt(); bottomMargin = (16 * d).toInt()
            })
            return e
        }

        val address = field(getString(R.string.address_label), prefs.getString("address", "")!!, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        // Search network: finds PCs on the same Wi-Fi without Tailscale; tapping one connects to it.
        val results = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        lateinit var passwordField: EditText
        val searchButton = TextView(this).apply {
            text = getString(R.string.search)
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Colors.TEXT)
            background = Colors.box(Colors.SURFACE, Colors.LINE, d)
            setPadding(0, (9 * d).toInt(), 0, (9 * d).toInt())
        }
        fun rowText(message: String) = TextView(this).apply {
            text = message
            textSize = 13f
            setTextColor(Colors.TEXT_DIM)
            setPadding(0, (4 * d).toInt(), 0, (4 * d).toInt())
        }
        searchButton.setOnClickListener {
            searchButton.isEnabled = false
            results.removeAllViews()
            results.addView(rowText(getString(R.string.searching)))
            worker.execute {
                val found = runCatching { searchLan() }.getOrDefault(emptyList())
                runOnUiThread {
                    searchButton.isEnabled = true
                    results.removeAllViews()
                    results.addView(rowText(getString(if (found.isEmpty()) R.string.none_found else R.string.found_some)))
                    for (pc in found) results.addView(TextView(this).apply {
                        text = "${pc.name}   ${pc.address}"
                        textSize = 14f
                        setTextColor(Colors.TEXT)
                        background = Colors.box(Colors.SURFACE, Colors.LINE, d)
                        setPadding((12 * d).toInt(), (10 * d).toInt(), (12 * d).toInt(), (10 * d).toInt())
                        setOnClickListener {
                            // Connect to this PC directly (without Tailscale), leaving the saved settings untouched.
                            startActivity(Intent(this@MainActivity, StreamActivity::class.java)
                                .putExtra("address", pc.address).putExtra("port", pc.port)
                                .putExtra("password", passwordField.text.toString()).putExtra("tailscale", false))
                        }
                    }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (6 * d).toInt() })
                }
            }
        }
        root.addView(searchButton, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (-8 * d).toInt() })
        root.addView(results, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = (16 * d).toInt() })

        val port = field(getString(R.string.port), prefs.getInt("port", 47800).toString(), InputType.TYPE_CLASS_NUMBER)
        val password = field(getString(R.string.password), prefs.getString("password", "")!!, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        passwordField = password
        val sensitivity = field(getString(R.string.sensitivity), prefs.getFloat("sensitivity", 1.5f).toString(), InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)

        // Quality: saved with one tap. Auto picks the step based on the connection.
        root.addView(TextView(this).apply {
            text = getString(R.string.quality)
            textSize = 13f
            setTextColor(Colors.TEXT_DIM)
        })
        val qualityHint = TextView(this).apply {
            textSize = 12f
            setTextColor(Colors.TEXT_DIM)
            setPadding(0, 0, 0, (16 * d).toInt())
        }
        val options = listOf(getString(R.string.auto) to -1) + LEVELS.mapIndexed { i, s -> getString(s.nameId) to i }
        val buttons = options.map { (name, value) ->
            TextView(this).apply {
                text = name
                textSize = 14f
                gravity = Gravity.CENTER
                setTextColor(Colors.TEXT)
                setPadding(0, (9 * d).toInt(), 0, (9 * d).toInt())
                tag = value
            }
        }
        fun selectQuality(selected: Int) {
            buttons.forEach {
                it.background = if (it.tag == selected) Colors.box(Colors.ACCENT, Colors.ACCENT, d) else Colors.box(Colors.SURFACE, Colors.LINE, d)
            }
            qualityHint.text = if (selected < 0) getString(R.string.auto_hint) else LEVELS[selected].message(this)
        }
        buttons.chunked(3).forEach { group ->
            val row = LinearLayout(this)
            group.forEach { b ->
                b.setOnClickListener {
                    prefs.edit().putInt("quality", b.tag as Int).apply()
                    selectQuality(b.tag as Int)
                }
                row.addView(b, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = (6 * d).toInt() })
            }
            root.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (6 * d).toInt() })
        }
        root.addView(qualityHint, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (6 * d).toInt() })
        selectQuality(prefs.getInt("quality", -1).coerceAtMost(LEVELS.lastIndex))

        tsCheck = CheckBox(this).apply {
            text = getString(R.string.ts_option)
            textSize = 14f
            setTextColor(Colors.TEXT)
            buttonTintList = android.content.res.ColorStateList.valueOf(Colors.ACCENT)
            isChecked = prefs.getBoolean("tailscale", false)
            setOnCheckedChangeListener { _, on ->
                prefs.edit().putBoolean("tailscale", on).apply()
                tsStatus.visibility = if (on) View.VISIBLE else View.GONE
                if (!on) loginButton.visibility = View.GONE
            }
        }
        root.addView(tsCheck)
        tsStatus = TextView(this).apply {
            textSize = 13f
            setTextColor(Colors.TEXT_DIM)
            text = getString(R.string.ts_starting)
            visibility = if (tsCheck.isChecked) View.VISIBLE else View.GONE
            setPadding(0, (4 * d).toInt(), 0, (8 * d).toInt())
        }
        root.addView(tsStatus)
        loginButton = TextView(this).apply {
            text = getString(R.string.ts_login)
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Colors.TEXT)
            background = Colors.box(Colors.SURFACE, Colors.LINE, d)
            setPadding(0, (10 * d).toInt(), 0, (10 * d).toInt())
            visibility = View.GONE
            setOnClickListener { if (loginUrl.isNotEmpty()) startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(loginUrl))) }
        }
        root.addView(loginButton, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = (12 * d).toInt() })

        val error = TextView(this).apply { setTextColor(Color.rgb(0xe5, 0x48, 0x4d)); textSize = 13f }
        root.addView(error)

        root.addView(TextView(this).apply {
            text = getString(R.string.connect)
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = Colors.box(Colors.ACCENT, Colors.ACCENT, d)
            setPadding(0, (12 * d).toInt(), 0, (12 * d).toInt())
            setOnClickListener {
                val p = port.text.toString().toIntOrNull()
                val h = sensitivity.text.toString().replace(',', '.').toFloatOrNull()
                val a = address.text.toString().trim()
                when {
                    a.isEmpty() -> error.text = getString(R.string.error_address)
                    p == null || p !in 1..65535 -> error.text = getString(R.string.error_port)
                    h == null || h <= 0f -> error.text = getString(R.string.error_sensitivity)
                    tsCheck.isChecked && !tsReady -> error.text = getString(R.string.error_ts)
                    else -> {
                        error.text = ""
                        prefs.edit().putString("address", a).putInt("port", p)
                            .putString("password", password.text.toString()).putFloat("sensitivity", h).apply()
                        startActivity(Intent(this@MainActivity, StreamActivity::class.java))
                    }
                }
            }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (8 * d).toInt() })

        setContentView(ScrollView(this).apply {
            setBackgroundColor(Colors.BACKGROUND)
            addView(root)
        })
    }
}
