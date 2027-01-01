package com.cutbypham.tinymanga

import android.annotation.SuppressLint
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ProgressBar
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import eu.kanade.tachiyomi.network.CloudflareSolver

/**
 * In-app WebView sharing Android's CookieManager with NetworkHelper.
 * Supports manual browsing and automatic Cloudflare challenge verification.
 */
class WebViewActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_URL = "extra_url"
        const val EXTRA_AUTO_SOLVE = "extra_auto_solve"
        const val EXTRA_SOLVE_TOKEN = "extra_solve_token"
        const val EXTRA_SOLVE_HOST = "extra_solve_host"
        const val EXTRA_USER_AGENT = "extra_user_agent"
        private const val AUTO_SOLVE_TIMEOUT_MS = 40_000L
    }

    private lateinit var webView: WebView
    private lateinit var etUrl: EditText
    private lateinit var pbProgress: ProgressBar

    private var autoSolve = false
    private var solveToken: String? = null
    private var solveHost: String? = null
    private var solveTargetUrl: String? = null
    private var solveDone = false
    private val solveHandler = Handler(Looper.getMainLooper())
    private val solveTimeout = Runnable { finishAutoSolve(false) }
    private val solvePoller = object : Runnable {
        override fun run() {
            if (!autoSolve || solveDone) return
            if (CloudflareSolver.hasClearanceCookie(solveTargetUrl.orEmpty())) {
                finishAutoSolve(true)
                return
            }
            solveHandler.postDelayed(this, 400L)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowInsetsHelper.enableEdgeToEdge(this)
        setContentView(R.layout.activity_webview)

        autoSolve = intent.getBooleanExtra(EXTRA_AUTO_SOLVE, false)
        solveToken = intent.getStringExtra(EXTRA_SOLVE_TOKEN)
        solveHost = intent.getStringExtra(EXTRA_SOLVE_HOST)
        val requestedUa = intent.getStringExtra(EXTRA_USER_AGENT)

        etUrl = findViewById(R.id.etWebUrl)
        webView = findViewById(R.id.webView)
        pbProgress = findViewById(R.id.pbWebProgress)

        // Edge-to-edge system-bar + keyboard (IME) insets across Android 13–16
        val webRoot = window.decorView.findViewById<View>(android.R.id.content)
        WindowInsetsHelper.applySystemBarInsets(
            root = webRoot,
            topViews = listOf(findViewById(R.id.webTopBar)),
            imeBottomViews = listOf(webView)
        )
        androidx.core.view.ViewCompat.requestApplyInsets(webRoot)

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            userAgentString = if (!requestedUa.isNullOrBlank()) {
                requestedUa
            } else {
                eu.kanade.tachiyomi.network.NetworkHelper.default.defaultUserAgent
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                if (url != null) {
                    etUrl.setText(url)
                    solveTargetUrl = url
                }
                pbProgress.visibility = View.GONE
                CookieManager.getInstance().flush()
                if (autoSolve && !solveDone &&
                    CloudflareSolver.hasClearanceCookie(solveTargetUrl.orEmpty())
                ) {
                    finishAutoSolve(true)
                }
            }
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (newProgress in 1..99) {
                    pbProgress.visibility = View.VISIBLE
                    pbProgress.progress = newProgress
                } else {
                    pbProgress.visibility = View.GONE
                }
            }
        }

        findViewById<ImageButton>(R.id.btnWebBack).setOnClickListener {
            if (autoSolve && !solveDone) finishAutoSolve(false) else finish()
        }
        findViewById<ImageButton>(R.id.btnWebReload).setOnClickListener {
            val entered = etUrl.text?.toString()?.trim().orEmpty()
            val current = webView.url.orEmpty()
            if (entered.isNotEmpty() && entered != current) {
                loadEnteredUrl()
            } else {
                webView.reload()
            }
        }
        etUrl.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                loadEnteredUrl()
                true
            } else {
                false
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (autoSolve && !solveDone) {
                    finishAutoSolve(false)
                } else if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        val initialUrl = intent.getStringExtra(EXTRA_URL)
        if (!initialUrl.isNullOrBlank()) {
            val normalized = normalizeUrl(initialUrl)
            solveTargetUrl = normalized
            etUrl.setText(normalized)
            webView.loadUrl(normalized)
            if (autoSolve) {
                etUrl.clearFocus()
                Toast.makeText(this, "Completing site verification...", Toast.LENGTH_SHORT).show()
                solveHandler.postDelayed(solvePoller, 500L)
                solveHandler.postDelayed(solveTimeout, AUTO_SOLVE_TIMEOUT_MS)
            }
        }
    }

    private fun finishAutoSolve(success: Boolean) {
        if (!autoSolve || solveDone) return
        solveDone = true
        solveHandler.removeCallbacksAndMessages(null)
        if (success) {
            CookieManager.getInstance().flush()
        }
        val host = solveHost
        val token = solveToken
        if (!host.isNullOrBlank() && !token.isNullOrBlank()) {
            CloudflareSolver.submitResult(host, token, success)
        }
        if (!isFinishing) finish()
    }

    private fun loadEnteredUrl() {
        val raw = etUrl.text?.toString()?.trim().orEmpty()
        if (raw.isEmpty()) return
        webView.loadUrl(normalizeUrl(raw))
    }

    private fun normalizeUrl(raw: String): String {
        return if (raw.startsWith("http://") || raw.startsWith("https://")) {
            raw
        } else {
            "https://$raw"
        }
    }

    override fun onDestroy() {
        if (autoSolve && !solveDone) {
            solveDone = true
            solveHandler.removeCallbacksAndMessages(null)
            val host = solveHost
            val token = solveToken
            if (!host.isNullOrBlank() && !token.isNullOrBlank()) {
                CloudflareSolver.submitResult(host, token, false)
            }
        }
        CookieManager.getInstance().flush()
        webView.destroy()
        super.onDestroy()
    }
}
