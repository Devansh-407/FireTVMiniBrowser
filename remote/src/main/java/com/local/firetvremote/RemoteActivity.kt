package com.local.firetvremote

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognizerIntent
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.Executors
import kotlin.math.abs

class RemoteActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var tvTabInfo: TextView
    private lateinit var etLink: EditText
    private lateinit var shortcutsContainer: LinearLayout

    private val executor = Executors.newSingleThreadExecutor()
    private val udpExecutor = Executors.newSingleThreadExecutor()
    private var udpSocket: DatagramSocket? = null
    private var cachedIpStr: String = ""
    private var cachedInetAddr: InetAddress? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pollRunnable = object : Runnable {
        override fun run() {
            fetchState()
            mainHandler.postDelayed(this, 3000)
        }
    }

    // Touchpad state
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var totalMove = 0f
    private var pendingDx = 0f
    private var pendingDy = 0f
    private var lastSendTime = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_remote)

        tvStatus = findViewById(R.id.tvStatus)
        tvTabInfo = findViewById(R.id.tvTabInfo)
        etLink = findViewById(R.id.etLink)
        shortcutsContainer = findViewById(R.id.shortcutsContainer)

        bindButtons()
        bindTouchpad()
    }

    override fun onResume() {
        super.onResume()
        // When user re-opens TV Remote app while casting, automatically stop casting!
        if (ScreenCastService.isCasting) {
            startService(Intent(this, ScreenCastService::class.java).setAction(ScreenCastService.ACTION_STOP))
            Toast.makeText(this, "Screen Cast stopped", Toast.LENGTH_SHORT).show()
        }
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

    private fun vibrateTap(v: View) {
        v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
    }

    private fun bindButtons() {
        findViewById<Button>(R.id.btnCast).setOnClickListener {
            vibrateTap(it); requestScreenCast()
        }
        findViewById<Button>(R.id.btnIp).setOnClickListener {
            vibrateTap(it); showIpDialog()
        }
        findViewById<Button>(R.id.btnSpeak).setOnClickListener {
            vibrateTap(it); startPhoneVoice()
        }
        findViewById<Button>(R.id.btnTypeHere).setOnClickListener {
            vibrateTap(it); sendTypeText(submit = true)
        }
        findViewById<Button>(R.id.btnOpenHere).setOnClickListener {
            vibrateTap(it); sendLink(newTab = false)
        }
        findViewById<Button>(R.id.btnOpenNewTab).setOnClickListener {
            vibrateTap(it); sendLink(newTab = true)
        }

        etLink.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_GO) {
                sendTypeText(submit = true)
                true
            } else {
                false
            }
        }

        findViewById<Button>(R.id.btnMouseClick).setOnClickListener {
            vibrateTap(it); sendMouse(0f, 0f, click = true, scrollY = 0)
        }
        findViewById<Button>(R.id.btnScrollUp).setOnClickListener {
            vibrateTap(it); sendMouse(0f, 0f, click = false, scrollY = -320)
        }
        findViewById<Button>(R.id.btnScrollDown).setOnClickListener {
            vibrateTap(it); sendMouse(0f, 0f, click = false, scrollY = 320)
        }

        findViewById<Button>(R.id.btnBack).setOnClickListener {
            vibrateTap(it); sendKey("back")
        }
        findViewById<Button>(R.id.btnReload).setOnClickListener {
            vibrateTap(it); sendKey("reload")
        }
        findViewById<Button>(R.id.btnHome).setOnClickListener {
            vibrateTap(it); sendKey("home")
        }
        findViewById<Button>(R.id.btnRw10).setOnClickListener {
            vibrateTap(it); sendKey("media_rw10")
        }
        findViewById<Button>(R.id.btnPlayPause).setOnClickListener {
            vibrateTap(it); sendKey("media_play_pause")
        }
        findViewById<Button>(R.id.btnFf10).setOnClickListener {
            vibrateTap(it); sendKey("media_ff10")
        }
        findViewById<Button>(R.id.btnMute).setOnClickListener {
            vibrateTap(it); sendKey("vol_mute")
        }
        findViewById<Button>(R.id.btnVolDown).setOnClickListener {
            vibrateTap(it); sendKey("vol_down")
        }
        findViewById<Button>(R.id.btnVolUp).setOnClickListener {
            vibrateTap(it); sendKey("vol_up")
        }
        findViewById<Button>(R.id.btnPrevTab).setOnClickListener {
            vibrateTap(it); sendKey("prev_tab")
        }
        findViewById<Button>(R.id.btnNextTab).setOnClickListener {
            vibrateTap(it); sendKey("next_tab")
        }
        findViewById<Button>(R.id.btnCloseTab).setOnClickListener {
            vibrateTap(it); sendKey("close_tab")
        }
        findViewById<Button>(R.id.btnCursor).setOnClickListener {
            vibrateTap(it); sendKey("cursor")
        }
        findViewById<Button>(R.id.btnAddShortcut).setOnClickListener {
            vibrateTap(it); showAddShortcutDialog()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun bindTouchpad() {
        val touchpad = findViewById<View>(R.id.touchpad)
        touchpad.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    lastTouchX = event.x
                    lastTouchY = event.y
                    totalMove = 0f
                    pendingDx = 0f
                    pendingDy = 0f
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.x - lastTouchX) * 1.9f
                    val dy = (event.y - lastTouchY) * 1.9f
                    lastTouchX = event.x
                    lastTouchY = event.y
                    totalMove += abs(dx) + abs(dy)
                    pendingDx += dx
                    pendingDy += dy

                    val now = SystemClock.uptimeMillis()
                    if (now - lastSendTime >= 16 && (abs(pendingDx) >= 0.5f || abs(pendingDy) >= 0.5f)) {
                        sendMouse(pendingDx, pendingDy, click = false, scrollY = 0)
                        pendingDx = 0f
                        pendingDy = 0f
                        lastSendTime = now
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    if (totalMove < 22f) {
                        vibrateTap(v)
                        sendMouse(0f, 0f, click = true, scrollY = 0)
                    } else if (abs(pendingDx) >= 1f || abs(pendingDy) >= 1f) {
                        sendMouse(pendingDx, pendingDy, click = false, scrollY = 0)
                        pendingDx = 0f
                        pendingDy = 0f
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    true
                }
                else -> false
            }
        }
    }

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

    private fun requestScreenCast() {
        // Ask RECORD_AUDIO on Android 10+ so phone media audio casts to Fire TV too
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO_PERM)
            return
        }
        launchScreenCastPrompt()
    }

    private fun launchScreenCastPrompt() {
        val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        @Suppress("DEPRECATION")
        startActivityForResult(mgr.createScreenCaptureIntent(), REQ_CAST)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_AUDIO_PERM) {
            // Proceed to cast either way (with audio if allowed, video-only if denied)
            launchScreenCastPrompt()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_SPEECH && resultCode == Activity.RESULT_OK) {
            val spoken = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()?.trim().orEmpty()
            if (spoken.isNotEmpty()) {
                // Exact same behavior as "Type in Box": clears & writes directly into the focused TV textbox!
                postJson(
                    "/api/type",
                    JSONObject().put("text", spoken).put("submit", true),
                    successToast = "Typed in box: $spoken"
                )
            }
        } else if (requestCode == REQ_CAST && resultCode == Activity.RESULT_OK && data != null) {
            val svcIntent = Intent(this, ScreenCastService::class.java)
                .putExtra(ScreenCastService.EXTRA_RESULT_CODE, resultCode)
                .putExtra(ScreenCastService.EXTRA_RESULT_DATA, data)
                .putExtra(ScreenCastService.EXTRA_TV_IP, getTvIp())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svcIntent)
            } else {
                startService(svcIntent)
            }
            Toast.makeText(this, "Casting to TV! Open TV Remote again to stop.", Toast.LENGTH_SHORT).show()
            // Send phone app to background so user's phone screen starts projecting immediately
            moveTaskToBack(true)
        }
    }

    private fun sendTypeText(submit: Boolean) {
        val text = etLink.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) {
            Toast.makeText(this, "Type text first", Toast.LENGTH_SHORT).show()
            return
        }
        postJson(
            "/api/type",
            JSONObject().put("text", text).put("submit", submit),
            successToast = "Typed in TV box"
        )
        etLink.setText("")
    }

    private fun sendLink(newTab: Boolean) {
        val url = etLink.text?.toString()?.trim().orEmpty()
        if (url.isEmpty()) {
            Toast.makeText(this, "Type a search or link first", Toast.LENGTH_SHORT).show()
            return
        }
        postJson(
            "/api/open",
            JSONObject().put("url", url).put("newTab", newTab),
            successToast = if (newTab) "Opened in new tab" else "Opened on TV"
        )
        etLink.setText("")
    }

    private fun sendKey(action: String) {
        postJson("/api/key", JSONObject().put("action", action))
    }

    private fun sendMouse(dx: Float, dy: Float, click: Boolean, scrollY: Int) {
        // Ultra-low-latency UDP fire-and-forget (zero TCP handshake, zero HTTP lag!)
        val ip = getTvIp()
        val msg = when {
            click -> "C"
            scrollY != 0 -> "S:$scrollY"
            else -> "M:${"%.1f".format(dx)},${"%.1f".format(dy)}"
        }
        udpExecutor.execute {
            try {
                if (udpSocket == null) {
                    udpSocket = DatagramSocket()
                }
                if (cachedIpStr != ip || cachedInetAddr == null) {
                    cachedInetAddr = InetAddress.getByName(ip)
                    cachedIpStr = ip
                }
                val bytes = msg.toByteArray(Charsets.UTF_8)
                val pkt = DatagramPacket(bytes, bytes.size, cachedInetAddr, 8081)
                udpSocket?.send(pkt)
            } catch (_: Exception) {
                // Ignore transient packet drop on Wi-Fi
            }
        }
    }

    override fun onDestroy() {
        try {
            udpSocket?.close()
        } catch (_: Exception) {
        }
        udpSocket = null
        udpExecutor.shutdownNow()
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun postJson(
        path: String,
        payload: JSONObject,
        successToast: String? = null,
        refreshAfter: Boolean = true
    ) {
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
                val code = conn.responseCode
                conn.disconnect()
                if (code == 200) {
                    if (successToast != null) {
                        mainHandler.post {
                            Toast.makeText(this, successToast, Toast.LENGTH_SHORT).show()
                        }
                    }
                    if (refreshAfter) {
                        mainHandler.postDelayed({ fetchState() }, 250)
                    }
                } else {
                    mainHandler.post {
                        Toast.makeText(this, "TV error: HTTP $code", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (_: Exception) {
                mainHandler.post {
                    tvStatus.text = "Not connected — open Mini Browser on TV (${getTvIp()})"
                    tvStatus.setTextColor(ContextCompat.getColor(this, R.color.danger))
                    if (successToast != null) {
                        Toast.makeText(this, "Not connected to TV (${getTvIp()})", Toast.LENGTH_SHORT).show()
                    }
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
        tvTabInfo.text =
            "Mouse Pad  •  Tab ${activeTab + 1}/$tabCount" + if (cursorOn) "  •  Cursor ON" else ""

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
                    vibrateTap(it)
                    postJson(
                        "/api/open",
                        JSONObject().put("url", url).put("newTab", false),
                        successToast = "Opening $label on TV"
                    )
                }
            }

            val delBtn = Button(this).apply {
                text = "×"
                textSize = 18f
                setTextColor(ContextCompat.getColor(context, R.color.text))
                setBackgroundResource(R.drawable.btn_danger_bg)
                layoutParams = LinearLayout.LayoutParams(dp(50), dp(52))
                setOnClickListener {
                    vibrateTap(it)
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
                        JSONObject().put("label", name).put("url", url),
                        successToast = "Saved: $name"
                    )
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
        private const val REQ_CAST = 9002
        private const val REQ_AUDIO_PERM = 9003
    }
}
