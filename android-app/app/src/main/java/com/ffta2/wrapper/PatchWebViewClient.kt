package com.ffta2.wrapper

import android.content.Context
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL

class PatchWebViewClient(
    private val context: Context
) : WebViewClient() {

    companion object {
        private const val TAG = "PatchWV"
        private const val ASSET_PATCH = "patch.js"

        // UA que usamos tanto en MainActivity (WebSettings) como aquí,
        // para no tocar WebView.getSettings() desde el hilo de background.
        const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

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

    // Solo interceptar la navegación principal
    if (!req.isForMainFrame) return null

    // Obtener la URL solicitada
    val uri = req.url ?: return null

    // Solo interceptar ffta2.dev
    if (uri.host != "ffta2.dev") return null

    // No interceptar subrutas
    val path = uri.path ?: ""
    if (path.isNotEmpty() && path != "/") {
        Log.i(TAG, "▶ NO interceptar (subruta): $uri")
        return null
    }

    Log.i(TAG, "▶ intercepting main frame: $uri")

    return try {
        val resp = fetchAndPatch(uri.toString())

        Log.i(
            TAG,
            if (resp == null) {
                "◀ null (deja pasar original)"
            } else {
                "◀ HTML parcheado OK"
            }
        )

        resp
    } catch (e: Throwable) {
        Log.e(TAG, "✖ intercept FALLÓ, cae al original", e)
        null
    }
}

    // ⚠️ Este método corre en un hilo de background.
// NO tocar view.settings ni ningún API de WebView desde aquí.
    private fun fetchAndPatch(url: String): WebResourceResponse? {
    val conn = (URL(url).openConnection() as HttpURLConnection).apply {
        requestMethod = "GET"
        instanceFollowRedirects = true
        connectTimeout = 15000
        readTimeout = 15000
        val cookies = CookieManager.getInstance().getCookie(url)
        if (!cookies.isNullOrEmpty()) setRequestProperty("Cookie", cookies)
        setRequestProperty("User-Agent", DESKTOP_UA)
        setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
    }

    val code = conn.responseCode
    val contentType = conn.contentType ?: "(none)"
    Log.i(TAG, "GET $url -> $code, ct=$contentType")
    if (code !in 200..299) return null
    if (!contentType.contains("text/html", ignoreCase = true)) return null

    var charset = "utf-8"
    val cs = Regex("charset=([\\w\\-]+)", RegexOption.IGNORE_CASE)
        .find(contentType)?.groupValues?.get(1)
    if (!cs.isNullOrEmpty()) charset = cs

    var html: String
    conn.inputStream.use { ins ->
        html = ins.bufferedReader(charset(charset)).readText()
    }
    Log.i(TAG, "HTML descargado: ${html.length} chars")

    val patch = readFromAssets()
    Log.i(TAG, "patch.js: ${patch.length} chars, primera línea: ${patch.lineSequence().firstOrNull()}")
    val inject = "<script>\n$patch\n</script>"

    val headRegex = Regex("(<head[^>]*>)", RegexOption.IGNORE_CASE)
    val injected = if (headRegex.containsMatchIn(html)) {
        // Variante LAMBDA: no interpreta $ ni ${...} como grupos de regex.
        // Imprescindible porque patch.js contiene template literals como
        // `width=${DESKTOP_WIDTH}` y Matcher.replaceAll explotaría.
        headRegex.replace(html) { m -> m.value + inject }
    } else {
        Log.w(TAG, "no se encontró <head>, prepend del patch")
        inject + html
    }
    Log.i(TAG, "HTML inyectado: ${injected.length} chars")

    val bytes = injected.toByteArray(Charsets.UTF_8)

    // ⚠️ mimeType = SOLO "text/html". Si le metes "text/html; charset=utf-8"
    // el WebView no lo reconoce y renderiza el HTML como texto plano.
    // El charset va en el segundo parámetro (encoding).
    return WebResourceResponse("text/html", "utf-8", ByteArrayInputStream(bytes))
}

    private fun readFromAssets(): String = try {
        context.assets.open(ASSET_PATCH)
            .bufferedReader(Charsets.UTF_8)
            .use { it.readText() }
    } catch (e: Throwable) {
        Log.e(TAG, "no se pudo leer assets/$ASSET_PATCH, uso fallback", e)
        MINIMAL_FALLBACK
    }
}