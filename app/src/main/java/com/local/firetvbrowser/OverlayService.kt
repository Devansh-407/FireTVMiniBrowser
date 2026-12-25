package com.local.firetvbrowser

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.os.Message
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.TextView

class OverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private var overlayView: View? = null
    private var overlayWebView: WebView? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        startForeground(NOTIFICATION_ID, buildNotification())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val url = intent?.getStringExtra(MainActivity.EXTRA_URL)
            ?.takeIf { it.isNotBlank() }
            ?: getString(R.string.default_home)

        if (overlayView == null) {
            createOverlayWindow(url)
        } else {
            overlayWebView?.loadUrl(url)
        }
        return START_NOT_STICKY
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createOverlayWindow(initialUrl: String) {
        val view = LayoutInflater.from(this).inflate(R.layout.view_overlay_browser, null)
        val titleView = view.findViewById<TextView>(R.id.tvOverlayTitle)
        val webView = view.findViewById<WebView>(R.id.overlayWebView)
        val btnExpand = view.findViewById<Button>(R.id.btnOverlayExpand)
        val btnClose = view.findViewById<Button>(R.id.btnOverlayClose)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val scheme = request?.url?.scheme?.lowercase().orEmpty()
                return !(scheme == "http" || scheme == "https")
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                titleView.text = view?.title?.takeIf { it.isNotBlank() } ?: "Mini Browser Overlay"
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            // Keep target="_blank" / window.open() inside the overlay WebView itself.
            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                val tempWebView = WebView(this@OverlayService)
                tempWebView.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        v: WebView?,
                        request: WebResourceRequest?
                    ): Boolean {
                        val nextUrl = request?.url?.toString()
                        if (!nextUrl.isNullOrBlank()) {
                            webView.loadUrl(nextUrl)
                        }
                        tempWebView.destroy()
                        return true
                    }
                }
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                transport.webView = tempWebView
                resultMsg.sendToTarget()
                return true
            }
        }

        btnExpand.setOnClickListener {
            val currentUrl = webView.url ?: initialUrl
            val expandIntent = Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(MainActivity.EXTRA_URL, currentUrl)
            startActivity(expandIntent)
            stopSelf()
        }

        btnClose.setOnClickListener { stopSelf() }

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val dm = resources.displayMetrics
        val params = WindowManager.LayoutParams(
            (dm.widthPixels * 0.55f).toInt(),
            (dm.heightPixels * 0.60f).toInt(),
            type,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 24
            y = 24
        }

        overlayView = view
        overlayWebView = webView
        windowManager.addView(view, params)
        webView.loadUrl(initialUrl)
    }

    private fun buildNotification(): Notification {
        val channelId = "overlay_browser_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                channelId,
                "Mini Browser Overlay",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(channel)
            return Notification.Builder(this, channelId)
                .setContentTitle("Mini Browser Overlay Active")
                .setContentText("Floating browser window is running")
                .setSmallIcon(R.drawable.ic_launcher)
                .build()
        }
        @Suppress("DEPRECATION")
        return Notification.Builder(this)
            .setContentTitle("Mini Browser Overlay Active")
            .setSmallIcon(R.drawable.ic_launcher)
            .build()
    }

    override fun onDestroy() {
        overlayWebView?.destroy()
        overlayWebView = null
        overlayView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        overlayView = null
        super.onDestroy()
    }

    companion object {
        private const val NOTIFICATION_ID = 4041
    }
}
