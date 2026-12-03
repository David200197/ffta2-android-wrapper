package com.ffta2.wrapper

import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * En DEBUG: intenta bajar patch.js del patch-server (online). Si lo logra, lo
 * usa y lo cachea en filesDir/patch.js. Si falla, usa esa cache o, en ultima
 * instancia, el patch.js empaquetado en assets.
 *
 * En RELEASE: usa SOLO assets/patch.js (autocontenido). Nunca toca la red
 * para el parche.
 */
class PatchWebViewClient(
    private val context: Context,
    private val patchUrl: String?   // null en release
) : WebViewClient() {

    companion object {
        private const val ASSET_PATCH = "patch.js"
        private const val CACHE_PATCH = "patch.js"

        // Ultimo recurso si ni assets ni server responden.
        private const val MINIMAL_FALLBACK =
            "(function(){var r=window.matchMedia.bind(window);" +
            "window.matchMedia=function(q){var m=r(q);" +
            "if(/\\(\\s*pointer\\s*:\\s*coarse\\s*\\)/.test(q))" +
            "try{Object.defineProperty(m,'matches',{get:function(){return /(\\(\\s*pointer\\s*:\\s*fine\\s*\\))/.test(q)},configurable:true})}catch(e){}" +
            "return m};console.warn('[ffta2-wrapper] sin patch.js (assets+server); fallback minimo')})();"
    }

    override fun shouldInterceptRequest(
        view: WebView?,
        request: WebResourceRequest?
    ): WebResourceResponse? {
        val req = request ?: return null
        if (!req.isForMainFrame) return null
        val url = req.url?.toString() ?: return null
        if (!url.startsWith("https://ffta2.dev")) return null
        return try {
            fetchAndPatch(url, view)
        } catch (e: Throwable) {
            null
        }
    }

    private fun fetchAndPatch(url: String, view: WebView?): WebResourceResponse? {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = true
            connectTimeout = 15000
            readTimeout = 15000
            val cookies = CookieManager.getInstance().getCookie(url)
            if (!cookies.isNullOrEmpty()) setRequestProperty("Cookie", cookies)
            setRequestProperty("User-Agent", view?.settings?.userAgentString ?: "Mozilla/5.0")
            setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        }

        val code = conn.responseCode
        if (code !in 200..299) return null

        val contentType = conn.contentType ?: "text/html"
        if (!contentType.contains("text/html", ignoreCase = true)) return null

        var charset = "utf-8"
        val cs = Regex("charset=([\\w\\-]+)", RegexOption.IGNORE_CASE)
            .find(contentType)?.groupValues?.get(1)
        if (!cs.isNullOrEmpty()) charset = cs

        var html: String
        conn.inputStream.use { ins ->
            html = ins.bufferedReader(charset(charset)).readText()
        }

        val patch = loadPatch()
        val inject = "<script>\n$patch\n</script>"

        val headRegex = Regex("(<head[^>]*>)", RegexOption.IGNORE_CASE)
        html = if (headRegex.containsMatchIn(html)) {
            html.replace(headRegex, "${'$'}1" + inject)
        } else {
            inject + html
        }

        val bytes = html.toByteArray(Charsets.UTF_8)
        return WebResourceResponse("text/html; charset=utf-8", "utf-8", ByteArrayInputStream(bytes))
    }

    // ------------------------------------------------------------------
    //  Carga del parche segun modo (DEBUG vs RELEASE)
    // ------------------------------------------------------------------
    private fun loadPatch(): String {
        // 1) RELEASE: solo assets (autocontenido), nunca red.
        if (!BuildConfig.DEBUG) return readFromAssets()

        // 2) DEBUG: intenta online.
        val online = patchUrl?.let { tryFetch(it) }
        if (online != null) {
            // Guarda copia persistente para el proximo arranque sin server.
            try { File(context.filesDir, CACHE_PATCH).writeText(online) } catch (_: Throwable) {}
            return online
        }

        // 3) DEBUG sin server: cache persistente.
        val cached = File(context.filesDir, CACHE_PATCH)
        if (cached.exists()) {
            return try { cached.readText() } catch (_: Throwable) { readFromAssets() }
        }

        // 4) DEBUG sin cache: assets empaquetado.
        return readFromAssets()
    }

    private fun tryFetch(url: String): String? = try {
        URL(url).readText(Charsets.UTF_8)
    } catch (_: Throwable) { null }

    private fun readFromAssets(): String = try {
        context.assets.open(ASSET_PATCH)
            .bufferedReader(Charsets.UTF_8)
            .use { it.readText() }
    } catch (_: Throwable) {
        MINIMAL_FALLBACK
    }
}