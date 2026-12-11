package com.ffta2.wrapper

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.FrameLayout
import kotlin.system.exitProcess

class MainActivity : Activity() {

    private lateinit var webView: WebView
    private lateinit var gamepad: GamepadOverlay

    // ---- Selector de archivos (ROM .nds) ----
    // El WebView NO abre dialogos de archivos por si mismo: le pide a la app
    // host via WebChromeClient.onShowFileChooser(). Sin esto, el boton
    // "Choose ROM" de ffta2.dev muere en silencio en Android.
    private var pendingFileCallback: ValueCallback<Array<Uri>>? = null

    companion object {
        private const val TARGET = "https://ffta2.dev/"
        private const val REQ_FILE_CHOOSER = 1001
    }

    // true cuando el WebView ya fue destruido (onDestroy / closeGame):
    // a partir de ahi, cualquier llamada al WebView lanzaria IllegalStateException.
    private var webViewDead = false

    // true solo entre onRenderProcessGone() y el onStop() de ESTA instancia:
    // evita que el "minimizar = cerrar" interprete un recreate() interno
    // (renderer muerto) como una salida del juego. Es de INSTANCIA y no
    // estatico a proposito: durante un recreate() puede llegar a ejecutarse
    // el onCreate de la Activity nueva ANTES que el onStop de la vieja, y un
    // flag estatico se resetearia demasiado pronto (la vieja veria false y
    // cerraria la app en vez de relanzarse). Cada instancia solo se mira a si
    // misma y el orden real del recreate() da igual.
    private var isRelaunching = false

    // true mientras el usuario esta en Ajustes concediendo el acceso
    // "No molestar" (desde el panel ⚡ o el dialogo de primera vez): el onStop
    // NO cierra el juego (misma excepcion que el selector de ROM). Al volver,
    // onResume lo limpia y el Booster se activa si ya concedio el permiso.
    private var awaitingDndPermission = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setupWindow()
        OptimalMode.apply(this)

        // BOOSTER MODE (v4.4): Modo Prioridad (DND "solo alarmas") + Game Mode
        // API. Idempotente: en el recreate() por renderer muerto detecta que
        // sigue activo y no duplica nada. Respeta la preferencia del boton ⚡.
        BoosterMode.apply(this)

        // NOTA (v4.3.2): Safe Browsing se desactiva via Manifest (ver
        // AndroidManifest.xml: meta-data "android.webkit.WebView.EnableSafeBrowsing").
        // NO meter aqui una llamada WebView.setSafeBrowsingEnabled(...): ese
        // metodo estatico NO EXISTE en android.webkit.WebView (el toggle real
        // es de instancia en WebSettings, API 27+) y NO COMPILA
        // ("Unresolved reference" — bug de la v4.3.1, corregido aqui).

        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)

        webView = WebView(this).apply {
            // Fondo negro para que cualquier "gap" durante la carga
            // o debajo del cutout combine con el tema oscuro del juego.
            setBackgroundColor(Color.BLACK)
        }

        // Mando virtual: se dibuja ENCIMA del WebView (burbuja flotante +
        // botones). Los toques que no caen sobre un boton pasan al juego.
        // El lambda rutea "abrir Ajustes del permiso No molestar" por ESTA
        // Activity (marca awaitingDndPermission para no cerrar el juego).
        gamepad = GamepadOverlay(this, webView) {
            awaitingDndPermission = true
            BoosterMode.openDndSettings(this)
        }

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(
                webView,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            addView(
                gamepad,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
        }
        setContentView(root)

        with(webView.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            cacheMode = WebSettings.LOAD_DEFAULT
            // ZOOM desactivado (fix "el zoom se activa solo"): sin soporte de
            // zoom el WebView no responde ni a pinch ni a doble-toque, que es
            // lo que disparaba el zoom jugando (toques rapidos). patch.js
            // ademas congela la escala en el meta viewport (user-scalable=no,
            // minimum-scale=maximum-scale=1). Para reactivarlo: true + quitar
            // el LOCK_ZOOM de patch.js.
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            loadWithOverviewMode = true
            useWideViewPort = true
            mediaPlaybackRequiresUserGesture = false
            userAgentString = PatchWebViewClient.DESKTOP_UA
            textZoom = 100
        }

        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(webView, true)

        // WebChromeClient CON soporte de <input type="file">.
        // El por defecto devuelve false en onShowFileChooser() -> el input
        // se cancela en silencio y el boton "Choose ROM" parece muerto.
        webView.webChromeClient = object : WebChromeClient() {

            @Suppress("DEPRECATION")
            override fun onShowFileChooser(
                view: WebView?,
                callback: ValueCallback<Array<Uri>>?,
                params: FileChooserParams?
            ): Boolean {
                if (callback == null) return false

                // Si habia un dialogo previo sin resolver, liberarlo
                // (si no, el WebView ignora futuras peticiones de archivos).
                pendingFileCallback?.onReceiveValue(null)
                pendingFileCallback = callback

                // NO usamos params.createIntent(): el accept del juego es
                // ".nds,.zip,..." y ".nds" no es un MIME type valido, con lo
                // que muchos selectores no muestran nada o crashea el intent.
                // Con "*/*" ves todos los archivos y eliges tu ROM.
                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }

                return try {
                    @Suppress("DEPRECATION")
                    startActivityForResult(
                        Intent.createChooser(intent, "Elige tu ROM (.nds / .zip)"),
                        REQ_FILE_CHOOSER
                    )
                    true
                } catch (e: ActivityNotFoundException) {
                    // No hay app que sepa abrir el selector: liberar y fallar.
                    pendingFileCallback = null
                    callback.onReceiveValue(null)
                    false
                }
            }
        }

        // ORDEN IMPORTANTE (fix de la inyección intermitente):
        //  1) registrar el document-start script y el cliente SIEMPRE, también al
        //     restaurar la Activity (antes, con savedInstanceState != null el
        //     WebView quedaba SIN PatchWebViewClient -> sin patch tras minimizar
        //     y que Android recreara la Activity);
        //  2) solo después cargar / restaurar.
        // v4.5 — además de avisar de los renderer muertos, el cliente avisa de
        // los ciclos de carga de página (onPageStarted/onPageFinished): mientras
        // carga un enlace, la burbuja del mando pasa a modo spinner y se cierra
        // cualquier modo abierto (acceso rápido o mando virtual).
        val client = PatchWebViewClient(
            this,
            onRenderProcessGone = {
                // Render process muerto (poca RAM). OJO: si el selector de ROM esta
                // abierto en ese momento, recrear encima romperia el callback (el
                // resultado llegaria a un WebView destruido): en ese caso la partida
                // ya esta perdida y cerramos limpio.
                runOnUiThread {
                    if (pendingFileCallback != null) {
                        closeGame()
                    } else {
                        isRelaunching = true
                        recreate()
                    }
                }
            },
            onLoadStarted = { gamepad.setLoading(true) },
            onLoadFinished = { gamepad.setLoading(false) }
        )
        client.documentStartActive = PatchWebViewClient.installDocumentStartScript(webView, this)
        webView.webViewClient = client

        val restored = savedInstanceState != null && webView.restoreState(savedInstanceState) != null
        if (!restored) webView.loadUrl(TARGET)

        // Oculta las barras en cuanto el decorView este attachado.
        window.decorView.post { hideSystemBars() }

        // BOOSTER (v4.4): primera vez (y solo esa), pedir el acceso
        // "No molestar" para el Modo Prioridad. Google exige concederlo a
        // mano en Ajustes; si el usuario dice "Ahora no", el permiso seguira
        // accesible desde el panel ⚡ (boton power).
        maybeShowDndDialog()
    }

    // ======================================================================
    // BOOSTER MODE (v4.4) — dialogo de primera vez del permiso DND
    // ======================================================================

    private fun maybeShowDndDialog() {
        if (!BoosterMode.shouldAskForPermission(this)) return
        BoosterMode.markPermissionAsked(this)
        AlertDialog.Builder(this)
            .setTitle("Booster Mode")
            .setMessage(
                "El Booster Mode silencia llamadas y notificaciones " +
                    "(excepto alarmas) mientras juegas, y muestra el estado del " +
                    "dispositivo (temperatura, batería, memoria) desde el botón " +
                    "\u26A1 del mando.\n\n" +
                    "Para silenciar notificaciones, Android exige conceder a la app " +
                    "el acceso \"No molestar\" una sola vez, a mano, en Ajustes.\n\n" +
                    "¿Concederlo ahora?"
            )
            .setPositiveButton("Abrir Ajustes") { _, _ ->
                awaitingDndPermission = true
                BoosterMode.openDndSettings(this)
            }
            .setNegativeButton("Ahora no", null)
            .show()
    }

    // Recibe el archivo elegido y se lo entrega al <input type="file"> del
    // juego via el callback guardado. SIEMPRE hay que invocar
    // onReceiveValue() (tambien al cancelar): si no, el WebView queda
    // "pegado" y el boton deja de responder hasta reiniciar la app.
    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == REQ_FILE_CHOOSER) {
            val callback = pendingFileCallback
            pendingFileCallback = null

            val uris: Array<Uri>? = if (resultCode == RESULT_OK && data != null) {
                // Priorizar clipData (seleccion multiple); caer a data.data.
                val clip = data.clipData
                if (clip != null && clip.itemCount > 0) {
                    Array(clip.itemCount) { i -> clip.getItemAt(i).uri }
                } else {
                    data.data?.let { arrayOf(it) }
                }
            } else {
                null // cancelado por el usuario
            }
            callback?.onReceiveValue(uris)
            return
        }
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
    }

    override fun onResume() {
        super.onResume()
        // Reanuda el render/JS del WebView congelado en onPause(). Es un no-op
        // seguro si nunca se llego a pausar (primer arranque, Activity nueva).
        if (!webViewDead) webView.onResume()

        // BOOSTER: al volver de Ajustes (o de cualquier pausa) re-evaluar.
        // Si acaba de conceder el permiso "No molestar", el Modo Prioridad
        // se activa solo. apply() es idempotente y respeta si el usuario
        // apago el booster con ⚡.
        if (awaitingDndPermission) {
            awaitingDndPermission = false
            BoosterMode.apply(this)
            gamepad.onBoosterStateChanged()
        } else {
            BoosterMode.apply(this)
        }
    }

    override fun onPause() {
        // Si la app pasa a segundo plano con una tecla del mando pulsada,
        // soltarla para que el personaje no se quede caminando solo.
        gamepad.releaseAll()

        // Congela el render/JS del WebView mientras la Activity no este en
        // primer plano. Con la semantica "minimizar = cerrar" (v4.3.1) esto ya
        // NO es el ahorro principal (al minimizar se destruye todo en onStop),
        // pero sigue siendo util para las pausas que NO cierran el juego:
        //   - el selector de ROM abierto encima (el juego queda congelado y no
        //     quema CPU mientras buscas tu .nds),
        //   - el recreate() por renderer muerto,
        //   - estar en Ajustes concediendo el permiso del Booster (v4.4).
        if (!webViewDead) webView.onPause()
        super.onPause()
    }

    // ======================================================================
    // "MINIMIZAR = CERRAR EL JUEGO" (v4.3.1)
    //
    // Decisión de diseño: cualquier salida de la app (Home, recientes, abrir
    // otra app, bloquear pantalla...) se trata como CIERRE del juego:
    //   - onStop() cierra la Activity;
    //   - onDestroy() destruye el WebView (Chromium tumba su proceso renderer
    //     y libera TODA la RAM del juego al instante, sin esperar al LMK) y
    //     mata el proceso (0 bytes de RAM cacheada: el firewall/VPN deja de
    //     ser candidato a ser matado por falta de memoria);
    //   - al reabrir, la app arranca DE CERO (cold start). La sesión de Discord
    //     vive en cookies de disco, asi que el login persiste; solo se recarga
    //     la pagina, como abrir el juego en el PC de nuevo.
    //
    // Excepciones (NO es salir del juego):
    //   - isFinishing: ya se esta cerrando (back / closeGame) -> onDestroy.
    //   - pendingFileCallback != null: el selector de ROM (.nds) abre otra
    //     Activity ENCIMA; al volver seguimos en la partida.
    //   - awaitingDndPermission: el usuario esta en Ajustes concediendo el
    //     acceso "No molestar" del Booster Mode (v4.4); al volver seguimos en
    //     la partida.
    //   - isRelaunching: recreate() interno por render process muerto.
    // ======================================================================
    override fun onStop() {
        super.onStop()
        if (isFinishing) return
        if (pendingFileCallback != null) return
        if (awaitingDndPermission) return
        if (isRelaunching) {
            isRelaunching = false
            return
        }
        closeGame()
    }

    /** Cierre total de la app: Activity fuera (y de recents) + proceso muerto en onDestroy. */
    private fun closeGame() {
        if (isFinishing) return
        pendingFileCallback?.onReceiveValue(null)
        pendingFileCallback = null
        finishAndRemoveTask()
    }

    override fun onDestroy() {
        // BOOSTER: cierre REAL de la app (isFinishing) -> restaurar el DND
        // del usuario (su filtro de antes de jugar) y soltar el Game Mode.
        // En el recreate() por renderer muerto (isFinishing == false) NO se
        // toca: la partida sigue en la Activity nueva.
        if (isFinishing) {
            BoosterMode.restoreIfNeeded(this)
        }

        // Si la app muere con un dialogo abierto, liberar el callback.
        pendingFileCallback?.onReceiveValue(null)
        pendingFileCallback = null

        // Destruir el WebView (regla: quitarlo del arbol de vistas ANTES de
        // destroy()). Esto tumba los procesos de Chromium asociados y libera
        // TODA la RAM del juego inmediatamente (canvas, texturas, heap de V8).
        if (::webView.isInitialized && !webViewDead) {
            webViewDead = true
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.destroy()
        }

        super.onDestroy()

        // Muerte total del proceso al CERRAR (solo si isFinishing: NO en el
        // recreate() por renderer muerto). Sin proceso cacheado ocupando RAM,
        // el telefono recupera todo el margen de memoria y el firewall deja de
        // ser blanco del LMK. Cookies (sesion Discord) y preferencias ya estan
        // persistidas en disco: al reabrir, todo intacto.
        if (isFinishing) {
            exitProcess(0)
        }
    }

    // Edge-to-edge: dibujar bajo cutout + barras, barras transparentes
    private fun setupWindow() {
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Sin "contrast scrim" gris detras de las barras translucidas
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }

        // Ir debajo del cutout (notch / punch-hole)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        // Edge-to-edge real
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            )
        }
    }

    // Inmersivo sticky: barras ocultas, aparecen al deslizar desde el borde.
    private fun hideSystemBars() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val c = window.decorView.windowInsetsController ?: return
            c.hide(WindowInsets.Type.systemBars())
            c.systemBarsBehavior =
                WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Re-ocultar tras dialogos, rotacion, volver de segundo plano, etc.
        if (hasFocus) hideSystemBars()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // Solo para el recreate() por renderer muerto: guardar estado del WebView
        // vivo. Tras closeGame()/onDestroy ya no tiene sentido (y petaria).
        if (::webView.isInitialized && !webViewDead) webView.saveState(outState)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (!webViewDead && webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }
}
