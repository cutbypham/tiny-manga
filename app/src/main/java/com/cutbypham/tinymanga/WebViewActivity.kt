package com.cutbypham.tinymanga

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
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

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_webview)

        etUrl = findViewById(R.id.etWebUrl)
        webView = findViewById(R.id.webView)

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
                CookieManager.getInstance().flush()
            }
        }
        webView.webChromeClient = WebChromeClient()

        findViewById<Button>(R.id.btnWebGo).setOnClickListener {
            loadEnteredUrl()
        }
        etUrl.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                loadEnteredUrl()
                true
            } else {
                false
            }
        }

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
