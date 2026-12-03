package com.ffta2.wrapper

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.os.Bundle
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {

    private lateinit var webView: WebView

    companion object {
        private const val PREFS = "ffta2"
        private const val KEY_PATCH_URL = "patch_url"
        private const val DEFAULT_PATCH_URL = "http://192.168.1.50:8787/patch.js"
        private const val TARGET = "https://ffta2.dev/"

        // UA de escritorio para que el juego no reciba versiones "mobile".
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    }

    private var patchUrl: String = DEFAULT_PATCH_URL

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)

        webView = WebView(this)
        setContentView(webView)

        with(webView.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            cacheMode = WebSettings.LOAD_DEFAULT
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            loadWithOverviewMode = true
            useWideViewPort = true
            mediaPlaybackRequiresUserGesture = false
            userAgentString = UA
            textZoom = 100
        }

        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(webView, true)

        webView.webChromeClient = WebChromeClient()

        // Pulsacion larga sobre la web = reconfigurar la URL del patch-server.
        // Solo en debug: en release el parche va empaquetado en assets.
        webView.setOnLongClickListener {
            if (BuildConfig.DEBUG) {
                showUrlDialog(force = true)
                true
            } else {
                false
            }
        }

        patchUrl = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_PATCH_URL, null) ?: DEFAULT_PATCH_URL

        if (savedInstanceState == null) {
            // Primer arranque solo en debug: si la URL sigue siendo el default, pregunta.
            // En release no se pregunta nada: se usa assets/patch.js directamente.
            if (BuildConfig.DEBUG && patchUrl == DEFAULT_PATCH_URL) {
                showUrlDialog(force = false)
            } else {
                startLoading()
            }
        } else {
            webView.restoreState(savedInstanceState)
        }
    }

    private fun showUrlDialog(force: Boolean) {
        val ctx = this
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        val label = TextView(ctx).apply {
            text = "URL del patch-server (lo imprime 'node server.js' en tu PC):"
            setPadding(0, 0, 0, 24)
        }
        val input = EditText(ctx).apply {
            setText(patchUrl)
            setSelection(patchUrl.length)
            hint = "http://192.168.1.50:8787/patch.js"
        }
        container.addView(label)
        container.addView(input)

        AlertDialog.Builder(ctx)
            .setTitle("Configurar patch-server")
            .setView(container)
            .setCancelable(false)
            .setPositiveButton("Guardar") { _, _ ->
                val v = input.text.toString().trim()
                if (v.isNotEmpty()) {
                    patchUrl = v
                    getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .edit().putString(KEY_PATCH_URL, v).apply()
                }
                (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
                    .hideSoftInputFromWindow(input.windowToken, 0)
                startLoading()
            }
            .setNegativeButton(if (force) "Cancelar" else "Usar default") { _, _ ->
                (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
                    .hideSoftInputFromWindow(input.windowToken, 0)
                if (!force) startLoading()
            }
            .show()
    }

    private fun startLoading() {
        // Debug: pasa la URL -> el client intenta online, cachea, y cae a assets.
        // Release: pasa null -> el client usa SOLO assets/patch.js (autocontenido).
        val urlForClient = if (BuildConfig.DEBUG) patchUrl else null
        webView.webViewClient = PatchWebViewClient(this, urlForClient)
        if (webView.url == null) webView.loadUrl(TARGET)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }
}