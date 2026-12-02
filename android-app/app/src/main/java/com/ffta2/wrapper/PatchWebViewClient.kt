package com.ffta2.wrapper

import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Intercepta SOLO el documento HTML principal de ffta2.dev, lo descarga con
 * las cookies del WebView, inyecta el parche JS (traido fresco desde el
 * patch-server de tu PC) como primer <script> de <head>, y se lo devuelve al
 * WebView. Todo lo demas (JS, CSS, imagenes, WebSocket, XHR) fluye normal por
 * el WebView sobre el origen real https://ffta2.dev -> Discord OAuth, login y
 * multiplayer funcionan intactos.
 */
class PatchWebViewClient(private val patchUrl: String) : WebViewClient() {

    override fun shouldInterceptRequest(
        view: WebView?,
        request: WebResourceRequest?
    ): WebResourceResponse? {
        val req = request ?: return null
        // Solo el frame principal y solo ffta2.dev.
        if (!req.isForMainFrame) return null
        val url = req.url?.toString() ?: return null
        if (!url.startsWith("https://ffta2.dev")) return null
        return try {
            fetchAndPatch(url, view)
        } catch (e: Throwable) {
            null // si algo falla, el WebView carga la pagina original sin parche
        }
    }

    private fun fetchAndPatch(url: String, view: WebView?): WebResourceResponse? {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = true
            connectTimeout = 15000
            readTimeout = 15000
            // Forward de cookies del WebView (sesion, login, etc.).
            val cookies = CookieManager.getInstance().getCookie(url)
            if (!cookies.isNullOrEmpty()) setRequestProperty("Cookie", cookies)
            setRequestProperty(
                "User-Agent",
                view?.settings?.userAgentString ?: "Mozilla/5.0"
            )
            setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        }

        val code = conn.responseCode
        if (code !in 200..299) return null

        val contentType = conn.contentType ?: "text/html"
        if (!contentType.contains("text/html", ignoreCase = true)) return null

        var charset = "utf-8"
        val cs = Regex("charset=([\\w\\-]+)", RegexOption.IGNORE_CASE).find(contentType)?.groupValues?.get(1)
        if (!cs.isNullOrEmpty()) charset = cs

        var html: String
        conn.inputStream.use { ins ->
            html = ins.bufferedReader(charset(charset)).readText()
        }

        // Traer el parche fresco del patch-server de tu PC.
        val patch: String = try {
            URL(patchUrl).readText(Charsets.UTF_8)
        } catch (e: Throwable) {
            // Si el PC no esta disponible, fallback minimo: solo el bypass del gate.
            "(function(){var r=window.matchMedia.bind(window);" +
            "window.matchMedia=function(q){var m=r(q);" +
            "if(/\\(\\s*pointer\\s*:\\s*coarse\\s*\\)/.test(q))" +
            "try{Object.defineProperty(m,'matches',{get:function(){return /\\(\\s*pointer\\s*:\\s*fine\\s*\\)/.test(q)},configurable:true})}catch(e){}" +
            "return m};console.warn('[ffta2-wrapper] patch-server offline, usando fallback')})();"
        }

        val inject = "<script>\n$patch\n</script>"

        // Insertar el script como primer hijo de <head> (document-start efectivo).
        val headRegex = Regex("(<head[^>]*>)", RegexOption.IGNORE_CASE)
        // En Kotlin "$1" no es interpolation valida (es backreference de regex);
        // hay que escribir el '$' literal como ${'$'}.
        html = if (headRegex.containsMatchIn(html)) {
            html.replace(headRegex, "${'$'}1" + inject)
        } else {
            inject + html
        }

        val bytes = html.toByteArray(Charsets.UTF_8)
        return WebResourceResponse(
            "text/html; charset=utf-8",
            "utf-8",
            ByteArrayInputStream(bytes)
        )
    }
}
