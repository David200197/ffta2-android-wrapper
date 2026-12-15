package com.ffta2.wrapper

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Inyección de patch.js en ffta2.dev.
 *
 * CAPA 1 (principal, ~100% fiable): WebViewCompat.addDocumentStartJavaScript.
 *   Se registra UNA vez por WebView (ver [installDocumentStartScript]) y el motor
 *   la ejecuta en CADA documento nuevo del origen, antes de cualquier script de
 *   la página: primer arranque, reload, volver de segundo plano, restoreState,
 *   documento servido por service worker / cache / bfcache, redirects, etc.
 *   El HTML ya no se descarga ni se reescribe en Kotlin.
 *
 * CAPA 2 (WebView antiguo sin DOCUMENT_START_SCRIPT): se mantiene el método
 *   anterior (interceptar el HTML principal e inyectarlo tras <head>).
 *
 * CAPA 3 (red de seguridad, siempre): al terminar la carga se comprueba el flag
 *   window.__ffta2Patch y, si falta, se ejecuta el parche tarde.
 */
class PatchWebViewClient(
    context: Context,
    private val onRenderProcessGone: () -> Unit = {},
    // (v4.5) Ciclos de carga de página (hilo UI): el mando los usa para poner
    // la burbuja en modo "spinner" mientras navega un enlace y cerrar el
    // acceso rápido / mando virtual que estuvieran abiertos.
    // (v4.9) Ahora reciben la URL: el teclado nativo la usa para saber si el
    // IME de Android debe quedar bloqueado (páginas del juego) o no.
    private val onLoadStarted: (String?) -> Unit = {},
    private val onLoadFinished: (String?) -> Unit = {}
) : WebViewClient() {

    private val appContext = context.applicationContext

    companion object {
        private const val TAG = "PatchWV"
        private const val ASSET_MIN = "patch.min.js"
        private const val ASSET_SRC = "patch.js"

        // Orígenes donde corre el patch (sin path, sin barra final).
        private val ORIGIN_RULES = setOf("https://ffta2.dev", "https://*.ffta2.dev")

        const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

        // (v4.9) ¿Es una página del juego? Lo usan este cliente (interceptar)
        // y el teclado nativo (decidir si bloquea el IME de Android).
        fun isGameHost(host: String?): Boolean =
            host != null && (host.equals("ffta2.dev", true) || host.endsWith(".ffta2.dev", true))

        fun isGameUrl(url: String?): Boolean {
            if (url == null) return false
            val host = try {
                Uri.parse(url).host
            } catch (e: Throwable) {
                null
            }
            return isGameHost(host)
        }

        private const val MINIMAL_FALLBACK =
            "(function(){if(window.__ffta2Patch)return;window.__ffta2Patch={v:'fallback',at:Date.now()};" +
            "var r=window.matchMedia.bind(window);" +
            "window.matchMedia=function(q){var m=r(q);" +
            "if(/\\(\\s*pointer\\s*:\\s*coarse\\s*\\)/.test(q))" +
            "try{Object.defineProperty(m,'matches',{get:function(){return /(\\(\\s*pointer\\s*:\\s*fine\\s*\\))/.test(q)},configurable:true})}catch(e){}" +
            "return m};console.warn('[ffta2-wrapper] patch.js no encontrado en assets; fallback minimo')})();"

        @Volatile private var cachedPatch: String? = null

        /** Lee el patch UNA vez (prefiere el minificado) y lo cachea en memoria. */
        fun loadPatch(context: Context): String {
            cachedPatch?.let { return it }
            synchronized(this) {
                cachedPatch?.let { return it }
                val text = readAsset(context, ASSET_MIN)
                    ?: readAsset(context, ASSET_SRC)
                    ?: run {
                        Log.e(TAG, "no hay assets/$ASSET_MIN ni assets/$ASSET_SRC, uso fallback")
                        MINIMAL_FALLBACK
                    }
                cachedPatch = text
                return text
            }
        }

        private fun readAsset(context: Context, name: String): String? = try {
            context.applicationContext.assets.open(name)
                .bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (e: Throwable) {
            null
        }

        /**
         * Registra el patch como document-start script. LLAMAR ANTES de loadUrl()
         * y de restoreState(). Devuelve true si el WebView lo soporta.
         */
        fun installDocumentStartScript(webView: WebView, context: Context): Boolean {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                Log.w(TAG, "DOCUMENT_START_SCRIPT no soportado: uso interceptor de HTML")
                return false
            }
            return try {
                WebViewCompat.addDocumentStartJavaScript(webView, loadPatch(context), ORIGIN_RULES)
                Log.i(TAG, "document-start script registrado para $ORIGIN_RULES")
                true
            } catch (e: Throwable) {
                Log.e(TAG, "addDocumentStartJavaScript falló, uso interceptor de HTML", e)
                false
            }
        }
    }

    /** true = el patch lo inyecta el motor (CAPA 1); false = hay que reescribir el HTML (CAPA 2). */
    var documentStartActive: Boolean = false

    private fun isFfta2Host(host: String?): Boolean = isGameHost(host)

    // ---------------- CAPA 2: solo si NO hay document-start script ----------------
    override fun shouldInterceptRequest(
        view: WebView?,
        request: WebResourceRequest?
    ): WebResourceResponse? {
        if (documentStartActive) return null           // el motor ya inyecta; no tocar la red
        val req = request ?: return null
        if (!req.isForMainFrame) return null
        val uri = req.url ?: return null
        if (!isFfta2Host(uri.host)) return null
        if (!req.method.equals("GET", true)) return null

        return try {
            fetchAndPatch(uri.toString())
        } catch (e: Throwable) {
            Log.e(TAG, "✖ intercept FALLÓ, cae al original (la CAPA 3 lo parcheará tarde)", e)
            null
        }
    }

    // (v4.5) Empieza la carga de una página (frame principal): aviso al
    // mando — burbuja -> spinner. La llamada a super es no-op, higiene.
    // (v4.9) Además se informa de la URL que empieza a cargar.
    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
        super.onPageStarted(view, url, favicon)
        onLoadStarted(url?.toString())
    }

    // ---------------- CAPA 3: red de seguridad ----------------
    override fun onPageFinished(view: WebView?, url: String?) {
        super.onPageFinished(view, url)
        onLoadFinished(url?.toString()) // (v4.5) fin de la carga: fuera el spinner
        val v = view ?: return
        val host = Uri.parse(v.url ?: return).host
        if (!isFfta2Host(host)) return

        val patch = loadPatch(appContext)
        // El patch es idempotente (flag window.__ffta2Patch), pero comprobamos antes
        // para no reejecutar ni escribir logs de más.
        val js = "if(window.__ffta2Patch){'already'}else{(function(){\n$patch\n})();'late-injected'}"
        v.evaluateJavascript(js) { r ->
            if (r != "\"already\"") {
                Log.w(TAG, "⚠ patch ausente tras la carga ($r): re-inyectado tarde. documentStart=$documentStartActive")
            }
        }
    }

    // El render process puede morir al volver de segundo plano (poca RAM).
    // Sin esto, Android mata TODA la app; así recreamos la Activity limpia.
    override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
        Log.e(TAG, "render process gone (crash=${detail?.didCrash()}): recreando")
        onRenderProcessGone()
        return true
    }

    // ⚠️ Hilo de background: NO tocar APIs de WebView.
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
        if (code !in 200..299) return null
        if (!contentType.contains("text/html", ignoreCase = true)) return null

        var charset = "utf-8"
        val cs = Regex("charset=([\\w\\-]+)", RegexOption.IGNORE_CASE).find(contentType)?.groupValues?.get(1)
        if (!cs.isNullOrEmpty()) charset = cs

        val html = conn.inputStream.use { it.bufferedReader(charset(charset)).readText() }

        val inject = "<script>\n${loadPatch(appContext)}\n</script>"
        // Solo la PRIMERA aparición de <head>. Regex.replaceFirst no tiene variante
        // con lambda (y su String interpreta $), así que se corta por índices.
        val headMatch = Regex("<head[^>]*>", RegexOption.IGNORE_CASE).find(html)
        val injected = if (headMatch != null) {
            val end = headMatch.range.last + 1
            html.substring(0, end) + inject + html.substring(end)
        } else {
            inject + html
        }
        return WebResourceResponse("text/html", "utf-8", ByteArrayInputStream(injected.toByteArray(Charsets.UTF_8)))
    }
}
