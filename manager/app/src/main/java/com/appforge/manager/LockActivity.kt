package com.appforge.manager

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.webkit.WebViewAssetLoader

/** Full-screen lock shown on top of a protected app. */
class LockActivity : AppCompatActivity() {

    private lateinit var web: WebView
    private var pkg = ""

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        pkg = intent.getStringExtra("pkg") ?: ""

        web = WebView(this)
        web.setBackgroundColor(Color.BLACK)
        setContentView(web)

        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(request.url)

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                request.url.host != "appassets.androidplatform.net"
        }
        web.addJavascriptInterface(Bridge(), "LockBridge")
        load()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = goHome()
        })
    }

    private fun load() {
        web.loadUrl("https://appassets.androidplatform.net/assets/lock.html?pkg=" + Uri.encode(pkg))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val p = intent.getStringExtra("pkg") ?: return
        if (p != pkg) {
            pkg = p
            load()
        }
    }

    private fun goHome() {
        startActivity(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        finish()
    }

    override fun onDestroy() {
        web.destroy()
        super.onDestroy()
    }

    inner class Bridge {
        @JavascriptInterface
        fun entry(): String = Locks.get(this@LockActivity, pkg) ?: ""

        @JavascriptInterface
        fun label(): String = try {
            val pm = packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (e: Exception) {
            pkg
        }

        @JavascriptInterface
        fun ok() {
            GuardService.allow(pkg)
            runOnUiThread { finish() }
        }

        @JavascriptInterface
        fun biometric() {
            runOnUiThread {
                Bio.prompt(this@LockActivity, label()) { ok ->
                    web.evaluateJavascript("window.__bio&&window.__bio($ok)", null)
                }
            }
        }

        @JavascriptInterface
        fun home() {
            runOnUiThread { goHome() }
        }
    }
}
