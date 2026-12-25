package com.local.firetvbrowser

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Message
import android.os.SystemClock
import android.provider.Settings
import android.speech.RecognizerIntent
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.Menu
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private data class BrowserTab(
        val id: Long,
        val webView: WebView,
        var title: String = "New Tab"
    )

    private lateinit var rootContainer: FrameLayout
    private lateinit var toolbar: View
    private lateinit var tabStripScroll: HorizontalScrollView
    private lateinit var tabStrip: LinearLayout
    private lateinit var webContainer: FrameLayout
    private lateinit var webViewHost: FrameLayout
    private lateinit var fullscreenContainer: FrameLayout
    private lateinit var castOverlay: FrameLayout
    private lateinit var castImageView: ImageView
    private lateinit var progressBar: ProgressBar
    private lateinit var etUrl: EditText
    private lateinit var btnShortcuts: Button
    private lateinit var btnCursor: Button
    private lateinit var cursorView: View

    private val tabs = mutableListOf<BrowserTab>()
    private var activeTabIndex = -1
    private var nextTabId = 1L

    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    @Volatile
    private var cursorMode = false
    private var cursorX = 320f
    private var cursorY = 200f

    // Smooth 60fps D-pad cursor state (stops scrolling immediately on key release!)
    private var holdingLeft = false
    private var holdingRight = false
    private var holdingUp = false
    private var holdingDown = false
    private var cursorVelocity = 6f
    private var cursorLoopRunning = false

    @Volatile
    private var currentTitleSnapshot: String = "New Tab"
    @Volatile
    private var currentUrlSnapshot: String = ""
    @Volatile
    private var tabCountSnapshot: Int = 1
    private var pageTextZoom: Int = 90
    @Volatile
    private var adBlockEnabled: Boolean = true
    @Volatile
    private var desktopMode: Boolean = false

    private var remoteServer: LocalRemoteServer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        rootContainer = findViewById(R.id.rootContainer)
        val prefs = getSharedPreferences("firetv_browser_prefs", MODE_PRIVATE)
        pageTextZoom = prefs.getInt("text_zoom_v2", 90).coerceIn(70, 150)
        adBlockEnabled = prefs.getBoolean("adblock_enabled", true)
        desktopMode = prefs.getBoolean("desktop_mode", false)
        toolbar = findViewById(R.id.toolbar)
        tabStripScroll = findViewById(R.id.tabStripScroll)
        tabStrip = findViewById(R.id.tabStrip)
        webContainer = findViewById(R.id.webContainer)
        webViewHost = findViewById(R.id.webViewHost)
        fullscreenContainer = findViewById(R.id.fullscreenContainer)
        castOverlay = findViewById(R.id.castOverlay)
        castImageView = findViewById(R.id.castImageView)
        progressBar = findViewById(R.id.progressBar)
        etUrl = findViewById(R.id.etUrl)
        btnShortcuts = findViewById(R.id.btnShortcuts)
        btnCursor = findViewById(R.id.btnCursor)
        cursorView = findViewById(R.id.cursorView)
        cursorView.setLayerType(View.LAYER_TYPE_HARDWARE, null)

        bindControls()
        startRemoteServer()

        val initialUrl = intent?.getStringExtra(EXTRA_URL)
            ?.takeIf { it.isNotBlank() }
            ?: getString(R.string.default_home)
        createTab(initialUrl, switchToTab = true)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val url = intent.getStringExtra(EXTRA_URL)
        if (!url.isNullOrBlank()) {
            createTab(url, switchToTab = true)
        }
    }

    private fun bindControls() {
        findViewById<Button>(R.id.btnBack).setOnClickListener {
            currentWebView()?.let { if (it.canGoBack()) it.goBack() }
        }
        findViewById<Button>(R.id.btnForward).setOnClickListener {
            currentWebView()?.let { if (it.canGoForward()) it.goForward() }
        }
        findViewById<Button>(R.id.btnReload).setOnClickListener {
            currentWebView()?.reload()
        }
        findViewById<Button>(R.id.btnGo).setOnClickListener {
            loadInputUrl()
        }
        etUrl.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_GO ||
                (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                loadInputUrl()
                true
            } else {
                false
            }
        }
        findViewById<Button>(R.id.btnVoice).setOnClickListener { startVoiceInput() }
        btnShortcuts.setOnClickListener { showShortcutsMenu() }
        findViewById<Button>(R.id.btnNewTab).setOnClickListener {
            createTab(getString(R.string.default_home), switchToTab = true)
        }
        btnCursor.setOnClickListener { toggleCursorMode() }
        findViewById<Button>(R.id.btnRemote).setOnClickListener { showPhoneRemoteDialog() }
        findViewById<Button>(R.id.btnOverlay).setOnClickListener { launchOverlayMode() }
    }

    private fun loadInputUrl() {
        val raw = etUrl.text?.toString()?.trim().orEmpty()
        if (raw.isEmpty()) return
        val normalized = normalizeUrlOrSearch(raw)
        currentWebView()?.loadUrl(normalized)
        currentWebView()?.requestFocus()
    }

    private fun normalizeUrlOrSearch(input: String): String {
        val trimmed = input.trim()
        return when {
            trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true) -> trimmed
            trimmed.contains(" ") || !trimmed.contains(".") -> {
                "https://www.google.com/search?q=" + Uri.encode(trimmed)
            }
            else -> "https://$trimmed"
        }
    }

    private fun createTab(url: String?, switchToTab: Boolean = true): BrowserTab {
        val webView = buildConfiguredWebView()
        val tab = BrowserTab(id = nextTabId++, webView = webView)
        tabs.add(tab)

        val newIndex = tabs.lastIndex
        if (switchToTab) {
            selectTab(newIndex)
        } else {
            rebuildTabStrip()
        }

        if (!url.isNullOrBlank()) {
            webView.loadUrl(url)
        }
        return tab
    }

    private fun closeTab(index: Int) {
        if (index !in tabs.indices) return
        if (tabs.size == 1) {
            tabs[0].webView.loadUrl(getString(R.string.default_home))
            return
        }
        val removed = tabs.removeAt(index)
        removed.webView.stopLoading()
        removed.webView.destroy()

        val nextIndex = when {
            activeTabIndex > index -> activeTabIndex - 1
            activeTabIndex >= tabs.size -> tabs.lastIndex
            else -> activeTabIndex
        }
        val focusCloseIdx = index.coerceAtMost(tabs.lastIndex)
        selectTab(nextIndex, focusCloseTabIndex = focusCloseIdx)
    }

    private fun switchRelativeTab(delta: Int) {
        if (tabs.size <= 1) return
        val next = (activeTabIndex + delta + tabs.size) % tabs.size
        selectTab(next)
        Toast.makeText(
            this,
            "Tab ${next + 1}/${tabs.size}: ${tabs[next].title}",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun selectTab(index: Int, focusCloseTabIndex: Int? = null) {
        if (index !in tabs.indices) return
        val previous = tabs.getOrNull(activeTabIndex)
        activeTabIndex = index
        val active = tabs[index]
        // Pause background tabs so they don't eat Fire TV RAM/CPU while surfing or watching video
        if (previous != null && previous != active) {
            previous.webView.onPause()
        }
        active.webView.onResume()
        webViewHost.removeAllViews()
        (active.webView.parent as? ViewGroup)?.removeView(active.webView)
        webViewHost.addView(
            active.webView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        etUrl.setText(active.webView.url.orEmpty())
        currentTitleSnapshot = active.title
        currentUrlSnapshot = active.webView.url.orEmpty()
        tabCountSnapshot = tabs.size
        rebuildTabStrip(focusCloseTabIndex)
    }

    private fun rebuildTabStrip(focusCloseTabIndex: Int? = null) {
        tabCountSnapshot = tabs.size
        tabStrip.removeAllViews()
        val inflater = LayoutInflater.from(this)
        var closeButtonToFocus: View? = null
        tabs.forEachIndexed { index, tab ->
            val itemView = inflater.inflate(R.layout.item_tab, tabStrip, false)
            val titleView = itemView.findViewById<TextView>(R.id.tvTabTitle)
            val closeView = itemView.findViewById<TextView>(R.id.btnCloseTab)

            titleView.text = tab.title.ifBlank { "Tab ${index + 1}" }
            if (index == activeTabIndex) {
                titleView.setBackgroundColor(ContextCompat.getColor(this, R.color.tab_active))
                titleView.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
            } else {
                titleView.setBackgroundResource(R.drawable.btn_selector)
                titleView.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            }

            titleView.setOnClickListener { selectTab(index) }
            closeView.setOnClickListener { closeTab(index) }
            if (focusCloseTabIndex == index) {
                closeButtonToFocus = closeView
            }
            tabStrip.addView(itemView)
        }
        closeButtonToFocus?.let { target ->
            tabStrip.post { target.requestFocus() }
        }
    }

    private fun currentWebView(): WebView? {
        return tabs.getOrNull(activeTabIndex)?.webView
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun buildConfiguredWebView(): WebView {
        val webView = WebView(this)
        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.loadWithOverviewMode = true
        settings.useWideViewPort = true
        settings.textZoom = pageTextZoom
        settings.builtInZoomControls = true
        settings.displayZoomControls = false
        settings.mediaPlaybackRequiresUserGesture = false
        settings.cacheMode = WebSettings.LOAD_DEFAULT
        settings.setSupportMultipleWindows(true)
        settings.javaScriptCanOpenWindowsAutomatically = true
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        if (desktopMode) {
            settings.userAgentString =
                "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
        } else {
            // Native WebView UA loads fast lightweight mobile pages (huge speedup for YouTube/Google on Fire TV!)
            settings.userAgentString = WebSettings.getDefaultUserAgent(this)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            settings.offscreenPreRaster = true
        }
        webView.setInitialScale(0)
        // Keep WebView at default LAYER_TYPE_NONE (Activity is hardwareAccelerated="true").
        // Setting LAYER_TYPE_HARDWARE on a WebView forces offscreen backing textures on Fire OS,
        // which causes severe frame-by-frame video stutter while audio runs ahead!
        webView.setLayerType(View.LAYER_TYPE_NONE, null)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, true)
        }
        settings.allowFileAccess = false

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                if (adBlockEnabled) {
                    val host = request?.url?.host?.lowercase().orEmpty()
                    if (isBlockedAdHost(host)) {
                        return WebResourceResponse(
                            "text/plain",
                            "utf-8",
                            ByteArrayInputStream(ByteArray(0))
                        )
                    }
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase().orEmpty()
                return if (scheme == "http" || scheme == "https") {
                    false
                } else {
                    true
                }
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (view == currentWebView() && !url.isNullOrBlank()) {
                    etUrl.setText(url)
                    currentUrlSnapshot = url
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                val tab = tabs.firstOrNull { it.webView == view }
                if (tab != null) {
                    val pageTitle = view?.title?.trim().orEmpty()
                    if (pageTitle.isNotEmpty()) {
                        tab.title = pageTitle
                        if (view == currentWebView()) {
                            currentTitleSnapshot = pageTitle
                        }
                        rebuildTabStrip()
                    }
                }
                if (view == currentWebView() && !url.isNullOrBlank()) {
                    etUrl.setText(url)
                    currentUrlSnapshot = url
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (view == currentWebView()) {
                    progressBar.visibility = if (newProgress < 100) View.VISIBLE else View.GONE
                    progressBar.progress = newProgress
                }
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                val tab = tabs.firstOrNull { it.webView == view } ?: return
                if (!title.isNullOrBlank()) {
                    tab.title = title.trim()
                    if (view == currentWebView()) {
                        currentTitleSnapshot = tab.title
                    }
                    rebuildTabStrip()
                }
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                val newTab = createTab(url = null, switchToTab = true)
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                transport.webView = newTab.webView
                resultMsg.sendToTarget()
                return true
            }

            override fun onCloseWindow(window: WebView?) {
                val index = tabs.indexOfFirst { it.webView == window }
                if (index != -1) closeTab(index)
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (customView != null) {
                    callback?.onCustomViewHidden()
                    return
                }
                customView = view
                customViewCallback = callback
                clearCursorHolds()
                cursorView.visibility = View.GONE
                toolbar.visibility = View.GONE
                tabStripScroll.visibility = View.GONE
                webContainer.visibility = View.GONE
                fullscreenContainer.visibility = View.VISIBLE
                fullscreenContainer.addView(view)
            }

            override fun onHideCustomView() {
                fullscreenContainer.removeAllViews()
                fullscreenContainer.visibility = View.GONE
                toolbar.visibility = View.VISIBLE
                tabStripScroll.visibility = View.VISIBLE
                webContainer.visibility = View.VISIBLE
                if (cursorMode) cursorView.visibility = View.VISIBLE
                customViewCallback?.onCustomViewHidden()
                customView = null
                customViewCallback = null
            }
        }

        return webView
    }

    // ---- Voice Command (context-aware: URL bar on home screen, site search on YouTube/Google/etc.) ----
    private fun startVoiceInput() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak URL or search...")
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_VOICE_INPUT)
        } catch (_: Exception) {
            // Fire OS removes Google's RecognizerIntent and reserves the physical mic button for Alexa.
            // Best fallback on TV: focus the search/URL box and pop open the on-screen keyboard.
            val wv = currentWebView()
            if (wv != null && !isHomeUrl(wv.url)) {
                wv.evaluateJavascript(
                    "(function(){var el=document.querySelector('input#search,input[name=\"search_query\"],textarea[name=\"q\"],input[name=\"q\"],input[type=\"search\"]');if(el){el.focus();return true;}return false;})();"
                ) { found ->
                    if (found != "true") {
                        focusUrlBarWithKeyboard()
                    }
                }
            } else {
                focusUrlBarWithKeyboard()
            }
            Toast.makeText(
                this,
                "Alexa owns TV mic. Use the Fire TV Remote phone app's Mic button for direct voice!",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun focusUrlBarWithKeyboard() {
        etUrl.requestFocus()
        etUrl.setSelection(etUrl.text?.length ?: 0)
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(etUrl, InputMethodManager.SHOW_IMPLICIT)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VOICE_INPUT && resultCode == Activity.RESULT_OK) {
            val matches = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            val spoken = matches?.firstOrNull()?.trim().orEmpty()
            if (spoken.isNotEmpty()) {
                applyVoiceInput(spoken)
            }
        }
    }

    private fun isHomeUrl(url: String?): Boolean {
        val u = url?.trim()?.lowercase().orEmpty()
        if (u.isEmpty() || u == "about:blank") return true
        val home = getString(R.string.default_home).trim().lowercase().removeSuffix("/")
        val clean = u.substringBefore("?").removeSuffix("/")
        return clean == home || clean == "$home/"
    }

    private fun applyVoiceInput(spoken: String) {
        val wv = currentWebView()
        val url = wv?.url.orEmpty()

        // On app home/new-tab screen -> put voice text into the URL/search bar and go!
        if (wv == null || isHomeUrl(url)) {
            etUrl.setText(spoken)
            wv?.loadUrl(normalizeUrlOrSearch(spoken))
            Toast.makeText(this, "Searching: $spoken", Toast.LENGTH_SHORT).show()
            return
        }

        // On active websites (YouTube, Google, etc.) -> inject into focused/site search box.
        val quoted = JSONObject.quote(spoken)
        val js = """
            (function() {
              var text = $quoted;
              var target = document.activeElement;
              var isInput = target && (target.tagName === 'INPUT' || target.tagName === 'TEXTAREA' || target.isContentEditable);
              if (!isInput) {
                target = document.querySelector('input#search, input[name="search_query"], textarea[name="q"], input[name="q"], input[type="search"]');
              }
              if (!target) return false;
              target.focus();
              if (target.isContentEditable) {
                target.textContent = text;
              } else {
                target.value = text;
              }
              target.dispatchEvent(new Event('input', { bubbles: true }));
              target.dispatchEvent(new Event('change', { bubbles: true }));
              var form = target.closest('form');
              if (form) { form.submit(); }
              return true;
            })();
        """.trimIndent()

        wv.evaluateJavascript(js) { result ->
            if (result != "true") {
                // Fallback to URL/search bar if page has no search input.
                etUrl.setText(spoken)
                wv.loadUrl(normalizeUrlOrSearch(spoken))
            }
            Toast.makeText(this, "Voice: $spoken", Toast.LENGTH_SHORT).show()
        }
    }

    // ---- Shortcuts Dropdown ----
    private fun showShortcutsMenu() {
        val shortcuts = ShortcutStore.load(this)
        val popup = PopupMenu(this, btnShortcuts)
        val menu = popup.menu

        shortcuts.forEachIndexed { index, item ->
            menu.add(Menu.NONE, index, index, item.label)
        }
        val addId = 1000
        val saveCurrentId = 1001
        val removeId = 1002
        val closeCurrentTabId = 1003
        val zoomInId = 1004
        val zoomOutId = 1005
        val zoomResetId = 1006
        val adBlockId = 1007
        val siteModeId = 1008

        menu.add(Menu.NONE, addId, 100, "+ Add shortcut...")
        menu.add(Menu.NONE, saveCurrentId, 101, "★ Bookmark current page")
        if (shortcuts.isNotEmpty()) {
            menu.add(Menu.NONE, removeId, 102, "Remove shortcut...")
        }
        menu.add(Menu.NONE, adBlockId, 103, if (adBlockEnabled) "Speed Ad-Block: ON" else "Speed Ad-Block: OFF")
        menu.add(Menu.NONE, siteModeId, 104, if (desktopMode) "Site Mode: Desktop (switch to Fast)" else "Site Mode: Fast Mobile")
        menu.add(Menu.NONE, zoomInId, 105, "Zoom + (now ${pageTextZoom}%)")
        menu.add(Menu.NONE, zoomOutId, 106, "Zoom -")
        menu.add(Menu.NONE, zoomResetId, 107, "Zoom Reset (90%)")
        if (tabs.size > 1) {
            menu.add(Menu.NONE, closeCurrentTabId, 108, "× Close current tab")
        }

        popup.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                addId -> showAddShortcutDialog(prefillLabel = "", prefillUrl = "")
                saveCurrentId -> {
                    val active = tabs.getOrNull(activeTabIndex)
                    showAddShortcutDialog(
                        prefillLabel = active?.title.orEmpty(),
                        prefillUrl = active?.webView?.url.orEmpty()
                    )
                }
                removeId -> showRemoveShortcutDialog()
                adBlockId -> {
                    adBlockEnabled = !adBlockEnabled
                    getSharedPreferences("firetv_browser_prefs", MODE_PRIVATE)
                        .edit()
                        .putBoolean("adblock_enabled", adBlockEnabled)
                        .apply()
                    Toast.makeText(
                        this,
                        if (adBlockEnabled) "Speed Ad-Block ON (faster browsing)" else "Speed Ad-Block OFF",
                        Toast.LENGTH_SHORT
                    ).show()
                    currentWebView()?.reload()
                }
                siteModeId -> {
                    desktopMode = !desktopMode
                    getSharedPreferences("firetv_browser_prefs", MODE_PRIVATE)
                        .edit()
                        .putBoolean("desktop_mode", desktopMode)
                        .apply()
                    val ua = if (desktopMode) {
                        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
                    } else {
                        WebSettings.getDefaultUserAgent(this)
                    }
                    tabs.forEach { it.webView.settings.userAgentString = ua }
                    Toast.makeText(
                        this,
                        if (desktopMode) "Desktop Mode ON" else "Fast Mobile Mode ON (much faster!)",
                        Toast.LENGTH_SHORT
                    ).show()
                    currentWebView()?.reload()
                }
                zoomInId -> applyTextZoom(pageTextZoom + 10)
                zoomOutId -> applyTextZoom(pageTextZoom - 10)
                zoomResetId -> applyTextZoom(90)
                closeCurrentTabId -> closeTab(activeTabIndex)
                else -> {
                    val picked = shortcuts.getOrNull(menuItem.itemId)
                    if (picked != null) {
                        currentWebView()?.loadUrl(picked.url)
                    }
                }
            }
            true
        }
        popup.show()
    }

    private fun applyTextZoom(newZoom: Int) {
        pageTextZoom = newZoom.coerceIn(70, 150)
        getSharedPreferences("firetv_browser_prefs", MODE_PRIVATE)
            .edit()
            .putInt("text_zoom_v2", pageTextZoom)
            .apply()
        tabs.forEach { it.webView.settings.textZoom = pageTextZoom }
        Toast.makeText(this, "Text size: ${pageTextZoom}%", Toast.LENGTH_SHORT).show()
    }

    private fun showAddShortcutDialog(prefillLabel: String, prefillUrl: String) {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_add_shortcut, null)
        val etLabel = view.findViewById<EditText>(R.id.etShortcutLabel)
        val etShortcutUrl = view.findViewById<EditText>(R.id.etShortcutUrl)
        etLabel.setText(prefillLabel)
        etShortcutUrl.setText(prefillUrl)

        AlertDialog.Builder(this)
            .setTitle("Add Shortcut")
            .setView(view)
            .setPositiveButton("Save") { _, _ ->
                val label = etLabel.text?.toString()?.trim().orEmpty()
                val rawUrl = etShortcutUrl.text?.toString()?.trim().orEmpty()
                if (label.isEmpty() || rawUrl.isEmpty()) {
                    Toast.makeText(this, "Enter both label and URL", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val list = ShortcutStore.load(this)
                list.add(ShortcutItem(label, normalizeUrlOrSearch(rawUrl)))
                ShortcutStore.save(this, list)
                Toast.makeText(this, "Saved shortcut: $label", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showRemoveShortcutDialog() {
        val list = ShortcutStore.load(this)
        if (list.isEmpty()) return
        val labels = list.map { "${it.label} (${it.url})" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Remove Shortcut")
            .setItems(labels) { _, which ->
                val removed = list.removeAt(which)
                ShortcutStore.save(this, list)
                Toast.makeText(this, "Removed: ${removed.label}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---- Full-window GPU-Accelerated 60fps Floating Cursor ----
    private fun clearCursorHolds() {
        holdingLeft = false
        holdingRight = false
        holdingUp = false
        holdingDown = false
        cursorVelocity = 6f
    }

    private fun moveCursorTo(x: Float, y: Float) {
        val maxX = (rootContainer.width - cursorView.width).coerceAtLeast(0).toFloat()
        val maxY = (rootContainer.height - cursorView.height).coerceAtLeast(0).toFloat()
        cursorX = x.coerceIn(0f, maxX)
        cursorY = y.coerceIn(0f, maxY)
        cursorView.translationX = cursorX
        cursorView.translationY = cursorY
    }

    private val cursorFrameRunnable = object : Runnable {
        override fun run() {
            if (!cursorMode || (!holdingLeft && !holdingRight && !holdingUp && !holdingDown)) {
                cursorLoopRunning = false
                cursorVelocity = 6f
                return
            }

            // Smooth acceleration: gentle for small clicks, fast across the TV screen
            cursorVelocity = (cursorVelocity + 0.9f).coerceAtMost(22f)
            var dx = 0f
            var dy = 0f
            if (holdingLeft) dx -= cursorVelocity
            if (holdingRight) dx += cursorVelocity
            if (holdingUp) dy -= cursorVelocity
            if (holdingDown) dy += cursorVelocity

            val h = rootContainer.height.toFloat().coerceAtLeast(1f)
            val edgeZone = h * 0.14f
            var scrolled = false

            // Controlled edge scroll: ONLY while actively holding Up/Down near top/bottom edge.
            // Stops INSTANTLY the moment you release the remote button!
            if (holdingDown && cursorY >= h - cursorView.height - edgeZone) {
                currentWebView()?.scrollBy(0, 16)
                scrolled = true
            } else if (holdingUp && cursorY <= edgeZone) {
                currentWebView()?.scrollBy(0, -16)
                scrolled = true
            }

            if (!scrolled || dx != 0f) {
                moveCursorTo(cursorX + dx, cursorY + dy)
            }

            cursorView.postOnAnimation(this)
        }
    }

    private fun ensureCursorLoop() {
        if (!cursorLoopRunning && cursorMode) {
            cursorLoopRunning = true
            cursorView.postOnAnimation(cursorFrameRunnable)
        }
    }

    private fun toggleCursorMode() {
        cursorMode = !cursorMode
        clearCursorHolds()
        if (cursorMode) {
            moveCursorTo(
                (rootContainer.width / 2f).coerceAtLeast(40f),
                (rootContainer.height / 2f).coerceAtLeast(40f)
            )
            cursorView.visibility = View.VISIBLE
            cursorView.bringToFront()
            btnCursor.text = "Cursor ON"
            Toast.makeText(
                this,
                "Smooth Cursor ON (OK clicks, Menu toggles, Back exits)",
                Toast.LENGTH_SHORT
            ).show()
        } else {
            cursorView.visibility = View.GONE
            btnCursor.text = "Cursor"
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        val action = event.action

        // Handle key release FIRST so edge scrolling & cursor movement stop instantly!
        if (action == KeyEvent.ACTION_UP && cursorMode) {
            when (code) {
                KeyEvent.KEYCODE_DPAD_LEFT -> { holdingLeft = false; return true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { holdingRight = false; return true }
                KeyEvent.KEYCODE_DPAD_UP -> { holdingUp = false; return true }
                KeyEvent.KEYCODE_DPAD_DOWN -> { holdingDown = false; return true }
            }
        }

        if (action == KeyEvent.ACTION_DOWN) {
            // Remote Rewind / Fast-Forward (or Page Up / Down) switches tabs directly
            // Menu / Play-Pause quickly toggles smooth Cursor Mode anywhere (great when trapped in A-Z selectors!)
            when (code) {
                KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_PAGE_UP -> {
                    switchRelativeTab(-1)
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_PAGE_DOWN -> {
                    switchRelativeTab(1)
                    return true
                }
                KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    toggleCursorMode()
                    return true
                }
                KeyEvent.KEYCODE_SEARCH -> {
                    startVoiceInput()
                    return true
                }
            }

            if (cursorMode) {
                when (code) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> { holdingLeft = true; ensureCursorLoop(); return true }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> { holdingRight = true; ensureCursorLoop(); return true }
                    KeyEvent.KEYCODE_DPAD_UP -> { holdingUp = true; ensureCursorLoop(); return true }
                    KeyEvent.KEYCODE_DPAD_DOWN -> { holdingDown = true; ensureCursorLoop(); return true }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                        if (event.repeatCount == 0) {
                            simulateTapOnRoot(
                                cursorX + cursorView.width / 2f,
                                cursorY + cursorView.height / 2f
                            )
                        }
                        return true
                    }
                    KeyEvent.KEYCODE_BACK -> {
                        toggleCursorMode()
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onPause() {
        clearCursorHolds()
        super.onPause()
    }

    private fun simulateTapOnRoot(x: Float, y: Float) {
        val downTime = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0)
        val up = MotionEvent.obtain(downTime, downTime + 40, MotionEvent.ACTION_UP, x, y, 0)
        rootContainer.dispatchTouchEvent(down)
        rootContainer.dispatchTouchEvent(up)
        down.recycle()
        up.recycle()
    }

    // ---- Built-in Mobile Remote Server (works on any phone over Wi-Fi) ----
    private fun startRemoteServer() {
        val server = LocalRemoteServer(
            port = 8080,
            listener = object : LocalRemoteServer.RemoteActionListener {
                override fun getStateJson(): JSONObject {
                    // Never call WebView methods from a background thread! Use UI-updated snapshots.
                    val shortcutsArr = JSONArray()
                    ShortcutStore.load(applicationContext).forEach {
                        shortcutsArr.put(JSONObject().put("label", it.label).put("url", it.url))
                    }
                    return JSONObject()
                        .put("title", currentTitleSnapshot)
                        .put("url", currentUrlSnapshot)
                        .put("activeTab", activeTabIndex.coerceAtLeast(0))
                        .put("tabCount", tabCountSnapshot.coerceAtLeast(1))
                        .put("cursor", cursorMode)
                        .put("shortcuts", shortcutsArr)
                }

                override fun onNavigate(urlOrQuery: String, openNewTab: Boolean) {
                    runOnUiThread {
                        val normalized = normalizeUrlOrSearch(urlOrQuery)
                        if (openNewTab) {
                            createTab(normalized, switchToTab = true)
                        } else {
                            currentWebView()?.loadUrl(normalized)
                        }
                    }
                }

                override fun onKeyAction(action: String) {
                    runOnUiThread {
                        when (action) {
                            "up" -> sendKey(KeyEvent.KEYCODE_DPAD_UP)
                            "down" -> sendKey(KeyEvent.KEYCODE_DPAD_DOWN)
                            "left" -> sendKey(KeyEvent.KEYCODE_DPAD_LEFT)
                            "right" -> sendKey(KeyEvent.KEYCODE_DPAD_RIGHT)
                            "ok" -> sendKey(KeyEvent.KEYCODE_DPAD_CENTER)
                            "back" -> onBackPressed()
                            "reload" -> currentWebView()?.reload()
                            "home" -> currentWebView()?.loadUrl(getString(R.string.default_home))
                            "prev_tab" -> switchRelativeTab(-1)
                            "next_tab" -> switchRelativeTab(1)
                            "new_tab" -> createTab(getString(R.string.default_home), switchToTab = true)
                            "close_tab" -> closeTab(activeTabIndex)
                            "cursor" -> toggleCursorMode()
                            "voice" -> startVoiceInput()
                            "overlay" -> launchOverlayMode()
                            "media_play_pause" -> controlHtmlVideo("toggle")
                            "media_rw10" -> controlHtmlVideo("rw10")
                            "media_ff10" -> controlHtmlVideo("ff10")
                            "vol_up" -> adjustTvVolume(AudioManager.ADJUST_RAISE)
                            "vol_down" -> adjustTvVolume(AudioManager.ADJUST_LOWER)
                            "vol_mute" -> adjustTvVolume(AudioManager.ADJUST_TOGGLE_MUTE)
                        }
                    }
                }

                override fun onAddShortcut(label: String, url: String) {
                    runOnUiThread {
                        val list = ShortcutStore.load(this@MainActivity)
                        list.add(ShortcutItem(label.trim(), normalizeUrlOrSearch(url)))
                        ShortcutStore.save(this@MainActivity, list)
                        Toast.makeText(this@MainActivity, "Shortcut added: $label", Toast.LENGTH_SHORT).show()
                    }
                }

                override fun onRemoveShortcut(index: Int) {
                    runOnUiThread {
                        val list = ShortcutStore.load(this@MainActivity)
                        if (index in list.indices) {
                            list.removeAt(index)
                            ShortcutStore.save(this@MainActivity, list)
                        }
                    }
                }

                override fun onVoiceText(text: String) {
                    runOnUiThread { applyVoiceInput(text) }
                }

                override fun onTypeText(text: String, submit: Boolean) {
                    runOnUiThread { typeIntoFocusedBox(text, submit) }
                }

                override fun onMouseEvent(dx: Float, dy: Float, click: Boolean, scrollY: Int) {
                    runOnUiThread {
                        if (scrollY != 0) {
                            currentWebView()?.scrollBy(0, scrollY)
                        }
                        if (!cursorMode && (dx != 0f || dy != 0f || click)) {
                            cursorMode = true
                            moveCursorTo(
                                (rootContainer.width / 2f).coerceAtLeast(40f),
                                (rootContainer.height / 2f).coerceAtLeast(40f)
                            )
                            cursorView.visibility = View.VISIBLE
                            cursorView.bringToFront()
                            btnCursor.text = "Cursor ON"
                        }
                        if (dx != 0f || dy != 0f) {
                            moveCursorTo(cursorX + dx, cursorY + dy)
                        }
                        if (click) {
                            simulateTapOnRoot(
                                cursorX + cursorView.width / 2f,
                                cursorY + cursorView.height / 2f
                            )
                        }
                    }
                }

                override fun onCastFrame(bitmap: Bitmap) {
                    runOnUiThread {
                        if (castOverlay.visibility != View.VISIBLE) {
                            clearCursorHolds()
                            cursorView.visibility = View.GONE
                            castOverlay.visibility = View.VISIBLE
                            castOverlay.bringToFront()
                        }
                        castImageView.setImageBitmap(bitmap)
                    }
                }

                override fun onCastStopped() {
                    runOnUiThread {
                        castOverlay.visibility = View.GONE
                        castImageView.setImageDrawable(null)
                        if (cursorMode && customView == null) {
                            cursorView.visibility = View.VISIBLE
                        }
                    }
                }
            }
        )
        remoteServer = server
        server.start()
    }

    private fun typeIntoFocusedBox(text: String, submit: Boolean) {
        // If user focused the app's own URL bar, type straight into it
        if (etUrl.hasFocus()) {
            etUrl.setText(text)
            etUrl.setSelection(text.length)
            if (submit) loadInputUrl()
            return
        }

        val wv = currentWebView() ?: return
        val quoted = JSONObject.quote(text)
        val doSubmit = if (submit) "true" else "false"
        // Explicitly clear existing text first, then write new text into the exact box the cursor clicked!
        val js = """
            (function() {
              var text = $quoted;
              var el = document.activeElement;
              var isEditable = el && (el.tagName === 'INPUT' || el.tagName === 'TEXTAREA' || el.isContentEditable);
              if (!isEditable) return false;
              if (el.isContentEditable) {
                el.textContent = '';
                el.textContent = text;
              } else {
                var proto = el.tagName === 'TEXTAREA' ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype;
                var setter = Object.getOwnPropertyDescriptor(proto, 'value');
                if (setter && setter.set) {
                  setter.set.call(el, '');
                  setter.set.call(el, text);
                } else {
                  el.value = '';
                  el.value = text;
                }
              }
              el.dispatchEvent(new Event('input', { bubbles: true }));
              el.dispatchEvent(new Event('change', { bubbles: true }));
              if ($doSubmit) {
                var form = el.closest('form');
                if (form) form.submit();
              }
              return true;
            })();
        """.trimIndent()

        wv.evaluateJavascript(js) { res ->
            if (res != "true") {
                Toast.makeText(
                    this,
                    "Pehle TV par kisi textbox mein click karo (cursor se)",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun controlHtmlVideo(cmd: String) {
        val wv = currentWebView() ?: return
        val js = when (cmd) {
            "toggle" -> """
                (function(){
                  var v = document.querySelector('video');
                  if (!v) return false;
                  if (v.paused) v.play(); else v.pause();
                  return true;
                })();
            """.trimIndent()
            "rw10" -> """
                (function(){
                  var v = document.querySelector('video');
                  if (!v) return false;
                  v.currentTime = Math.max(0, (v.currentTime || 0) - 10);
                  return true;
                })();
            """.trimIndent()
            "ff10" -> """
                (function(){
                  var v = document.querySelector('video');
                  if (!v) return false;
                  var d = isFinite(v.duration) ? v.duration : (v.currentTime + 10);
                  v.currentTime = Math.min(d, (v.currentTime || 0) + 10);
                  return true;
                })();
            """.trimIndent()
            else -> return
        }
        wv.evaluateJavascript(js) { res ->
            if (res != "true" && cmd == "toggle") {
                sendKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            }
        }
    }

    private fun adjustTvVolume(direction: Int) {
        val am = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
    }

    private fun isBlockedAdHost(host: String): Boolean {
        if (host.isEmpty()) return false
        for (pattern in BLOCKED_AD_DOMAINS) {
            if (host == pattern || host.endsWith(".$pattern")) return true
        }
        return false
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_RUNNING_LOW) {
            tabs.forEachIndexed { idx, tab ->
                if (idx != activeTabIndex) {
                    tab.webView.clearCache(false)
                }
            }
        }
    }

    private fun sendKey(keyCode: Int) {
        val down = KeyEvent(KeyEvent.ACTION_DOWN, keyCode)
        val up = KeyEvent(KeyEvent.ACTION_UP, keyCode)
        dispatchKeyEvent(down)
        dispatchKeyEvent(up)
    }

    private fun showPhoneRemoteDialog() {
        val url = remoteServer?.getLocalUrl() ?: "http://FIRE_TV_IP:8080"
        AlertDialog.Builder(this)
            .setTitle("Phone Remote (Same Wi-Fi)")
            .setMessage(
                "Open this link on your, Mummy's, or Papa's phone browser:\n\n" +
                    "$url\n\n" +
                    "Tip: In Chrome/Safari on the phone, tap 'Add to Home Screen' to save it as a phone app icon.\n" +
                    "You can control D-pad, switch/close tabs, paste any link, and add shortcuts!"
            )
            .setPositiveButton("OK", null)
            .show()
    }

    // ---- Floating Overlay ----
    private fun launchOverlayMode() {
        if (!Settings.canDrawOverlays(this)) {
            AlertDialog.Builder(this)
                .setTitle("Overlay permission needed")
                .setMessage(
                    "Grant 'Display over other apps' permission.\n\n" +
                        "On Fire TV Stick, run via ADB:\n" +
                        "adb shell appops set $packageName SYSTEM_ALERT_WINDOW allow"
                )
                .setPositiveButton("Open Settings") { _, _ ->
                    try {
                        startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:$packageName")
                            )
                        )
                    } catch (_: Exception) {
                        Toast.makeText(this, "Grant overlay via ADB command shown", Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }

        val url = currentWebView()?.url ?: getString(R.string.default_home)
        val intent = Intent(this, OverlayService::class.java).putExtra(EXTRA_URL, url)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        moveTaskToBack(true)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            castOverlay.visibility == View.VISIBLE -> {
                castOverlay.visibility = View.GONE
                castImageView.setImageDrawable(null)
            }
            customView != null -> {
                currentWebView()?.webChromeClient?.onHideCustomView()
            }
            cursorMode -> toggleCursorMode()
            currentWebView()?.canGoBack() == true -> currentWebView()?.goBack()
            tabs.size > 1 -> closeTab(activeTabIndex)
            else -> super.onBackPressed()
        }
    }

    override fun onDestroy() {
        remoteServer?.stop()
        remoteServer = null
        tabs.forEach { it.webView.destroy() }
        tabs.clear()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_URL = "extra_url"
        private const val REQ_VOICE_INPUT = 7001

        // Common heavy ad/tracker/popup domains blocked to keep Fire TV browsing & video smooth
        private val BLOCKED_AD_DOMAINS = setOf(
            "doubleclick.net",
            "googlesyndication.com",
            "googleadservices.com",
            "googletagservices.com",
            "googletagmanager.com",
            "google-analytics.com",
            "adnxs.com",
            "adsystem.com",
            "adservice.google.com",
            "popads.net",
            "popcash.net",
            "propellerads.com",
            "adsterra.com",
            "highperformanceformat.com",
            "effectivegatecpm.com",
            "profitableratecpm.com",
            "exoclick.com",
            "juicyads.com",
            "taboola.com",
            "outbrain.com",
            "mgid.com",
            "onclickads.net",
            "trafficjunky.net",
            "monetag.com",
            "hilltopads.net",
            "acscdn.com",
            "tsyndicate.com",
            "realsrv.com",
            "adskeeper.co.uk"
        )
    }
}
