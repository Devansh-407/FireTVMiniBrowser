package com.local.firetvbrowser

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Message
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.Menu
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private data class BrowserTab(
        val id: Long,
        val webView: WebView,
        var title: String = "New Tab"
    )

    private lateinit var toolbar: View
    private lateinit var tabStripScroll: View
    private lateinit var tabStrip: LinearLayout
    private lateinit var webContainer: FrameLayout
    private lateinit var webViewHost: FrameLayout
    private lateinit var fullscreenContainer: FrameLayout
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

    private var cursorMode = false
    private var cursorX = 320f
    private var cursorY = 200f
    private val cursorStep = 28f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        toolbar = findViewById(R.id.toolbar)
        tabStripScroll = findViewById(R.id.tabStripScroll)
        tabStrip = findViewById(R.id.tabStrip)
        webContainer = findViewById(R.id.webContainer)
        webViewHost = findViewById(R.id.webViewHost)
        fullscreenContainer = findViewById(R.id.fullscreenContainer)
        progressBar = findViewById(R.id.progressBar)
        etUrl = findViewById(R.id.etUrl)
        btnShortcuts = findViewById(R.id.btnShortcuts)
        btnCursor = findViewById(R.id.btnCursor)
        cursorView = findViewById(R.id.cursorView)

        bindControls()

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
        btnShortcuts.setOnClickListener { showShortcutsMenu() }
        findViewById<Button>(R.id.btnNewTab).setOnClickListener {
            createTab(getString(R.string.default_home), switchToTab = true)
        }
        btnCursor.setOnClickListener { toggleCursorMode() }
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
                "https://duckduckgo.com/?q=" + Uri.encode(trimmed)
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

    private fun selectTab(index: Int) {
        if (index !in tabs.indices) return
        activeTabIndex = index
        val active = tabs[index]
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
        rebuildTabStrip()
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
        selectTab(nextIndex)
    }

    private fun rebuildTabStrip() {
        tabStrip.removeAllViews()
        val inflater = LayoutInflater.from(this)
        tabs.forEachIndexed { index, tab ->
            val itemView = inflater.inflate(R.layout.item_tab, tabStrip, false)
            val titleView = itemView.findViewById<TextView>(R.id.tvTabTitle)
            val closeView = itemView.findViewById<TextView>(R.id.btnCloseTab)

            titleView.text = tab.title.ifBlank { "Tab ${index + 1}" }
            itemView.isSelected = index == activeTabIndex
            if (index == activeTabIndex) {
                itemView.setBackgroundColor(ContextCompat.getColor(this, R.color.tab_active))
            } else {
                itemView.setBackgroundResource(R.drawable.btn_selector)
            }

            titleView.setOnClickListener { selectTab(index) }
            closeView.setOnClickListener { closeTab(index) }
            tabStrip.addView(itemView)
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
        settings.builtInZoomControls = true
        settings.displayZoomControls = false
        settings.mediaPlaybackRequiresUserGesture = false
        settings.setSupportMultipleWindows(true)
        settings.javaScriptCanOpenWindowsAutomatically = true
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        settings.userAgentString =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase().orEmpty()
                // Keep all http/https navigation inside this app.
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
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                val tab = tabs.firstOrNull { it.webView == view }
                if (tab != null) {
                    val pageTitle = view?.title?.trim().orEmpty()
                    if (pageTitle.isNotEmpty()) {
                        tab.title = pageTitle
                        rebuildTabStrip()
                    }
                }
                if (view == currentWebView() && !url.isNullOrBlank()) {
                    etUrl.setText(url)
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
                    rebuildTabStrip()
                }
            }

            // Capture target="_blank" and window.open() as a new tab inside THIS app.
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
                customViewCallback?.onCustomViewHidden()
                customView = null
                customViewCallback = null
            }
        }

        return webView
    }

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

        menu.add(Menu.NONE, addId, 100, "+ Add shortcut...")
        menu.add(Menu.NONE, saveCurrentId, 101, "★ Bookmark current page")
        if (shortcuts.isNotEmpty()) {
            menu.add(Menu.NONE, removeId, 102, "🗑 Remove shortcut...")
        }

        popup.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                addId -> showAddShortcutDialog(prefillLabel = "", prefillUrl = "")
                saveCurrentId -> {
                    val active = tabs.getOrNull(activeTabIndex)
                    val url = active?.webView?.url.orEmpty()
                    val title = active?.title.orEmpty()
                    showAddShortcutDialog(prefillLabel = title, prefillUrl = url)
                }
                removeId -> showRemoveShortcutDialog()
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
                val url = normalizeUrlOrSearch(rawUrl)
                val list = ShortcutStore.load(this)
                list.add(ShortcutItem(label, url))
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

    private fun toggleCursorMode() {
        cursorMode = !cursorMode
        if (cursorMode) {
            cursorX = (webContainer.width / 2f).coerceAtLeast(40f)
            cursorY = (webContainer.height / 2f).coerceAtLeast(40f)
            cursorView.x = cursorX
            cursorView.y = cursorY
            cursorView.visibility = View.VISIBLE
            btnCursor.text = "Cursor ON"
            Toast.makeText(this, "D-pad moves cursor, OK clicks, Back exits cursor", Toast.LENGTH_SHORT).show()
        } else {
            cursorView.visibility = View.GONE
            btnCursor.text = "Cursor"
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (cursorMode && event.action == KeyEvent.ACTION_DOWN) {
            val maxX = (webContainer.width - cursorView.width).coerceAtLeast(0).toFloat()
            val maxY = (webContainer.height - cursorView.height).coerceAtLeast(0).toFloat()
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    cursorX = (cursorX - cursorStep).coerceIn(0f, maxX)
                    cursorView.x = cursorX
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    cursorX = (cursorX + cursorStep).coerceIn(0f, maxX)
                    cursorView.x = cursorX
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (cursorY <= 20f) {
                        currentWebView()?.scrollBy(0, -140)
                    } else {
                        cursorY = (cursorY - cursorStep).coerceIn(0f, maxY)
                        cursorView.y = cursorY
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (cursorY >= maxY - 20f) {
                        currentWebView()?.scrollBy(0, 140)
                    } else {
                        cursorY = (cursorY + cursorStep).coerceIn(0f, maxY)
                        cursorView.y = cursorY
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    simulateTapOnCurrentWebView(
                        cursorX + cursorView.width / 2f,
                        cursorY + cursorView.height / 2f
                    )
                    return true
                }
                KeyEvent.KEYCODE_BACK -> {
                    toggleCursorMode()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun simulateTapOnCurrentWebView(x: Float, y: Float) {
        val wv = currentWebView() ?: return
        val downTime = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0)
        val up = MotionEvent.obtain(downTime, downTime + 40, MotionEvent.ACTION_UP, x, y, 0)
        wv.dispatchTouchEvent(down)
        wv.dispatchTouchEvent(up)
        down.recycle()
        up.recycle()
    }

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
        tabs.forEach { it.webView.destroy() }
        tabs.clear()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_URL = "extra_url"
    }
}
