package com.ffta2.wrapper

import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Intercepta SOLO el HTML principal de ffta2.dev y le inyecta el parche
 * (assets/patch.js) ANTES de que cargue el bundle del juego.
 *
 * El parche vive exclusivamente en los assets del APK. Para iterar:
 * edita android-app/app/src/main/assets/patch.js y ejecuta dev.bat run.
 * Sin servidor Node, sin cache, sin red para el parche.
 */
class PatchWebViewClient(
    private val context: Context
) : WebViewClient() {

    companion object {
        private const val ASSET_PATCH = "patch.js"

        // Último recurso si el assets falta o está corrupto (no debería).
        private const val MINIMAL_FALLBACK =
            "(function(){var r=window.matchMedia.bind(window);" +
            "window.matchMedia=function(q){var m=r(q);" +
            "if(/\\(\\s*pointer\\s*:\\s*coarse\\s*\\)/.test(q))" +
            "try{Object.defineProperty(m,'matches',{get:function(){return /(\\(\\s*pointer\\s*:\\s*fine\\s*\\))/.test(q)},configurable:true})}catch(e){}" +
            "return m};console.warn('[ffta2-wrapper] patch.js no encontrado en assets; fallback minimo')})();"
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
        } catch (_: Throwable) {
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

        val patch = readFromAssets()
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

    private fun readFromAssets(): String = try {
        context.assets.open(ASSET_PATCH)
            .bufferedReader(Charsets.UTF_8)
            .use { it.readText() }
    } catch (_: Throwable) {
        MINIMAL_FALLBACK
    }
}