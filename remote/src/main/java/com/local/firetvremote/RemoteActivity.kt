package com.local.firetvremote

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognizerIntent
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

class RemoteActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var tvTabInfo: TextView
    private lateinit var etLink: EditText
    private lateinit var shortcutsContainer: LinearLayout

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pollRunnable = object : Runnable {
        override fun run() {
            fetchState()
            mainHandler.postDelayed(this, 3000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_remote)

        tvStatus = findViewById(R.id.tvStatus)
        tvTabInfo = findViewById(R.id.tvTabInfo)
        etLink = findViewById(R.id.etLink)
        shortcutsContainer = findViewById(R.id.shortcutsContainer)

        bindButtons()
    }

    override fun onResume() {
        super.onResume()
        mainHandler.post(pollRunnable)
    }

    override fun onPause() {
        mainHandler.removeCallbacks(pollRunnable)
        super.onPause()
    }

    private fun getTvIp(): String {
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        return prefs.getString(KEY_IP, getString(R.string.default_tv_ip))
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: getString(R.string.default_tv_ip)
    }

    private fun baseUrl(): String = "http://${getTvIp()}:8080"

    private fun bindButtons() {
        findViewById<Button>(R.id.btnIp).setOnClickListener { showIpDialog() }
        findViewById<Button>(R.id.btnSpeak).setOnClickListener { startPhoneVoice() }
        findViewById<Button>(R.id.btnOpenHere).setOnClickListener { sendLink(newTab = false) }
        findViewById<Button>(R.id.btnOpenNewTab).setOnClickListener { sendLink(newTab = true) }

        etLink.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO) {
                sendLink(newTab = false)
                true
            } else {
                false
            }
        }

        findViewById<Button>(R.id.btnUp).setOnClickListener { sendKey("up") }
        findViewById<Button>(R.id.btnDown).setOnClickListener { sendKey("down") }
        findViewById<Button>(R.id.btnLeft).setOnClickListener { sendKey("left") }
        findViewById<Button>(R.id.btnRight).setOnClickListener { sendKey("right") }
        findViewById<Button>(R.id.btnOk).setOnClickListener { sendKey("ok") }
        findViewById<Button>(R.id.btnBack).setOnClickListener { sendKey("back") }
        findViewById<Button>(R.id.btnReload).setOnClickListener { sendKey("reload") }
        findViewById<Button>(R.id.btnHome).setOnClickListener { sendKey("home") }
        findViewById<Button>(R.id.btnPrevTab).setOnClickListener { sendKey("prev_tab") }
        findViewById<Button>(R.id.btnNextTab).setOnClickListener { sendKey("next_tab") }
        findViewById<Button>(R.id.btnCloseTab).setOnClickListener { sendKey("close_tab") }
        findViewById<Button>(R.id.btnCursor).setOnClickListener { sendKey("cursor") }
        findViewById<Button>(R.id.btnAddShortcut).setOnClickListener { showAddShortcutDialog() }
    }

    // Uses phone's built-in Google Voice Recognition -> sends directly to Fire TV active tab/search!
    private fun startPhoneVoice() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak to search on Fire TV...")
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_SPEECH)
        } catch (_: Exception) {
            Toast.makeText(this, "Voice input not available on this phone", Toast.LENGTH_SHORT).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_SPEECH && resultCode == Activity.RESULT_OK) {
            val spoken = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()?.trim().orEmpty()
            if (spoken.isNotEmpty()) {
                postJson("/api/voice", JSONObject().put("text", spoken))
                Toast.makeText(this, "Sent to TV: $spoken", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun sendLink(newTab: Boolean) {
        val url = etLink.text?.toString()?.trim().orEmpty()
        if (url.isEmpty()) return
        postJson("/api/open", JSONObject().put("url", url).put("newTab", newTab))
        etLink.setText("")
        Toast.makeText(this, if (newTab) "Opened in new tab" else "Opened on TV", Toast.LENGTH_SHORT).show()
    }

    private fun sendKey(action: String) {
        postJson("/api/key", JSONObject().put("action", action))
    }

    private fun postJson(path: String, payload: JSONObject) {
        executor.execute {
            try {
                val conn = (URL(baseUrl() + path).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 2500
                    readTimeout = 2500
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
                conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
                conn.responseCode
                conn.disconnect()
                mainHandler.postDelayed({ fetchState() }, 250)
            } catch (_: Exception) {
                mainHandler.post {
                    tvStatus.text = "Not connected — open Mini Browser on TV (${getTvIp()})"
                    tvStatus.setTextColor(ContextCompat.getColor(this, R.color.danger))
                }
            }
        }
    }

    private fun fetchState() {
        executor.execute {
            try {
                val conn = (URL(baseUrl() + "/api/state").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 2000
                    readTimeout = 2000
                }
                val text = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8))
                    .use { it.readText() }
                conn.disconnect()
                val st = JSONObject(text)
                mainHandler.post { updateUiFromState(st) }
            } catch (_: Exception) {
                mainHandler.post {
                    tvStatus.text = "Not connected — open Mini Browser on TV (${getTvIp()})"
                    tvStatus.setTextColor(ContextCompat.getColor(this, R.color.danger))
                }
            }
        }
    }

    private fun updateUiFromState(st: JSONObject) {
        val title = st.optString("title", "Connected")
        val activeTab = st.optInt("activeTab", 0)
        val tabCount = st.optInt("tabCount", 1)
        val cursorOn = st.optBoolean("cursor", false)

        tvStatus.text = "Connected: ${title.ifBlank { "Ready" }}"
        tvStatus.setTextColor(ContextCompat.getColor(this, R.color.success))
        tvTabInfo.text = "Tab ${activeTab + 1} of $tabCount" + if (cursorOn) "  •  Cursor ON" else ""

        shortcutsContainer.removeAllViews()
        val arr = st.optJSONArray("shortcuts") ?: return
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val label = item.optString("label")
            val url = item.optString("url")

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }

            val openBtn = Button(this).apply {
                text = label
                textSize = 16f
                isAllCaps = false
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                setPadding(dp(14), 0, dp(14), 0)
                setTextColor(ContextCompat.getColor(context, R.color.text))
                setBackgroundResource(R.drawable.btn_neutral_bg)
                layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                    marginEnd = dp(8)
                }
                setOnClickListener {
                    postJson("/api/open", JSONObject().put("url", url).put("newTab", false))
                    Toast.makeText(context, "Opening $label on TV", Toast.LENGTH_SHORT).show()
                }
            }

            val delBtn = Button(this).apply {
                text = "×"
                textSize = 18f
                setTextColor(ContextCompat.getColor(context, R.color.text))
                setBackgroundResource(R.drawable.btn_danger_bg)
                layoutParams = LinearLayout.LayoutParams(dp(50), dp(52))
                setOnClickListener {
                    postJson("/api/shortcut/delete", JSONObject().put("index", i))
                }
            }

            row.addView(openBtn)
            row.addView(delBtn)
            shortcutsContainer.addView(row)
        }
    }

    private fun showIpDialog() {
        val input = EditText(this).apply {
            setText(getTvIp())
            hint = "e.g. 192.168.1.7"
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        AlertDialog.Builder(this)
            .setTitle("Fire TV IP Address")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val ip = input.text?.toString()?.trim().orEmpty()
                if (ip.isNotEmpty()) {
                    getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_IP, ip).apply()
                    fetchState()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showAddShortcutDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(4))
        }
        val etName = EditText(this).apply { hint = "Site name (e.g. News)" }
        val etUrl = EditText(this).apply { hint = "Link (e.g. https://example.com)" }
        layout.addView(etName)
        layout.addView(etUrl)

        AlertDialog.Builder(this)
            .setTitle("Add Saved Site")
            .setView(layout)
            .setPositiveButton("Save") { _, _ ->
                val name = etName.text?.toString()?.trim().orEmpty()
                val url = etUrl.text?.toString()?.trim().orEmpty()
                if (name.isNotEmpty() && url.isNotEmpty()) {
                    postJson(
                        "/api/shortcut/add",
                        JSONObject().put("label", name).put("url", url)
                    )
                    Toast.makeText(this, "Saved: $name", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val PREFS = "remote_prefs"
        private const val KEY_IP = "tv_ip"
        private const val REQ_SPEECH = 9001
    }
}
