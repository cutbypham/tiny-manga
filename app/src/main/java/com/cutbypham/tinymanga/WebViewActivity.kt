package com.cutbypham.tinymanga

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ProgressBar
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity

/**
 * Simple manual in-app WebView sharing Android's CookieManager with NetworkHelper.
 * Strictly manual user browsing — zero automatic CAPTCHA or anti-bot bypass.
 */
class WebViewActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_URL = "extra_url"
    }

    private lateinit var webView: WebView
    private lateinit var etUrl: EditText
    private lateinit var pbProgress: ProgressBar

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_webview)

        etUrl = findViewById(R.id.etWebUrl)
        webView = findViewById(R.id.webView)
        pbProgress = findViewById(R.id.pbWebProgress)

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
        }

        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                if (url != null) {
                    etUrl.setText(url)
                }
                pbProgress.visibility = View.GONE
                CookieManager.getInstance().flush()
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

        findViewById<ImageButton>(R.id.btnWebBack).setOnClickListener { finish() }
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
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        val initialUrl = intent.getStringExtra(EXTRA_URL)
        if (!initialUrl.isNullOrBlank()) {
            etUrl.setText(initialUrl)
            webView.loadUrl(normalizeUrl(initialUrl))
        }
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
        CookieManager.getInstance().flush()
        webView.destroy()
        super.onDestroy()
    }
}
