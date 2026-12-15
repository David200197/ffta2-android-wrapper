package com.ffta2.wrapper

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.inputmethod.InputMethodManager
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

    // (v4.9) Teclado nativo: capa propia de la app que SUSTITUYE al IME de
    // Android dentro del juego (ver NativeKeyboard.kt).
    private lateinit var nativeKeyboard: NativeKeyboard

    // ---- Teclado (v4.8) ----
    private lateinit var outer: FrameLayout        // raiz: contenido + boton de cerrar teclado
    private lateinit var content: FrameLayout      // WebView + mando; es lo que se desplaza
    private lateinit var keyboardButton: KeyboardCloseButton
    private var imeBottom = 0                      // alto del teclado en px (0 = cerrado)
    private var cutoutRight = 0
    private var navRight = 0                       // barra de navegacion (atras/inicio/recientes) visible a la derecha, px

    // ---- Selector de archivos (ROM .nds) ----
    // El WebView NO abre dialogos de archivos por si mismo: le pide a la app
    // host via WebChromeClient.onShowFileChooser(). Sin esto, el boton
    // "Choose ROM" de ffta2.dev muere en silencio en Android.
    private var pendingFileCallback: ValueCallback<Array<Uri>>? = null

    companion object {
        private const val TARGET = "https://ffta2.dev/"
        private const val REQ_FILE_CHOOSER = 1001

        // TECLADO (v4.8): boton nativo "ocultar teclado" encima del teclado,
        // como respaldo por si el teclado del usuario no trae el suyo.
        // Ponlo en false si prefieres solo la tecla "Hecho" del teclado.
        private const val SHOW_KEYBOARD_CLOSE_BUTTON = true

        // Posicion/tamano del boton (en dp). AJUSTA A OJO AQUI:
        //  - RIGHT: distancia al borde derecho. Mas grande = mas a la IZQUIERDA.
        //           (se le suma automaticamente el ancho de la barra de
        //           navegacion si esta visible)
        //  - BOTTOM: separacion sobre el teclado. Mas grande = mas ARRIBA.
        //  - SIZE: diametro del boton.
        private const val KEYBOARD_BTN_RIGHT_DP = 20
        private const val KEYBOARD_BTN_BOTTOM_DP = 8
        private const val KEYBOARD_BTN_SIZE_DP = 46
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

        webView = KeyboardWebView(this).apply {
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

        // (v4.9) TECLADO NATIVO: se crea con el WebView (le inyecta el texto
        // con evaluateJavascript) pero todavía no se añade a la jerarquía
        // hasta más abajo (va ENCIMA de todo). Respaldo: si el WebView pide
        // conexión de teclado con el IME bloqueado y el puente JS no ha
        // cargado aún, se abre igualmente.
        nativeKeyboard = NativeKeyboard(this, webView)
        (webView as? KeyboardWebView)?.let {
            it.onImeBlocked = { nativeKeyboard.onImeFallback() }
            // La primera página es el juego: IME bloqueado desde el arranque.
            it.blockIme = PatchWebViewClient.isGameUrl(TARGET)
        }

        content = FrameLayout(this).apply {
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

        // Boton nativo de cerrar teclado: encima de todo, oculto hasta que
        // aparezca el teclado (ver onKeyboardInsets).
        keyboardButton = KeyboardCloseButton(this).apply {
            visibility = View.GONE
            setOnClickListener { hideKeyboard() }
        }
        outer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(
                content,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            addView(
                keyboardButton,
                FrameLayout.LayoutParams(dpi(KEYBOARD_BTN_SIZE_DP), dpi(KEYBOARD_BTN_SIZE_DP)).apply {
                    gravity = Gravity.BOTTOM or Gravity.END
                }
            )
            // (v4.9) El teclado nativo va ENCIMA de todo (también del botón
            // de cerrar del IME, que solo aparece en páginas ajenas al
            // juego, como el login OAuth de Discord).
            addView(
                nativeKeyboard,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            // Solo OBSERVA los insets (no los consume): el mando sigue
            // recibiendo los suyos (cutout) como antes.
            setOnApplyWindowInsetsListener { v, insets ->
                onKeyboardInsets(insets)
                v.onApplyWindowInsets(insets)
            }
        }
        setContentView(outer)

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
            onLoadStarted = { url ->
                gamepad.setLoading(true)
                nativeKeyboard.onPageStarted(url)
            },
            onLoadFinished = { url ->
                gamepad.setLoading(false)
                nativeKeyboard.lateInject(url)
            }
        )
        client.documentStartActive = PatchWebViewClient.installDocumentStartScript(webView, this)
        webView.webViewClient = client

        // (v4.9) Puente del teclado nativo (interfaz JS + script
        // document-start). ANTES de loadUrl()/restoreState(), igual que el
        // patch: así el puente existe antes de que cargue la página.
        nativeKeyboard.install()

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

    // ======================================================================
    // TECLADO (v4.8 + v4.9 + v4.9.1)
    //
    // v4.9.1 — VALLADO ANTI-IME: en las paginas del juego el teclado de
    //  Android esta PROHIBIDO (null + onCheckIsTextEditor false en
    //  KeyboardWebView). Algunos Chromium/IME (GBoard, Samsung OneUI)
    //  conseguian abrirlo igual: si sus insets aparecen en el juego, se
    //  cierra AL INSTANTE (watchdog de onKeyboardInsets, con reintentos).
    //  La tecla OK pasa a ser "Enviar" y el teclado nativo adopta el diseño
    //  azul noche del teclado virtual descartado de patch.js (caja ARRIBA
    //  de la pantalla, teclado ABAJO, ENe en la fila principal, 3 capas).
    //
    // v4.9 — EN EL JUEGO ya NO se usa el IME de Android: al tocar un campo
    //  aparece el TECLADO NATIVO de la app (NativeKeyboard.kt), una capa
    //  sobre el juego con el fondo oscurecido, la caja de texto ARRIBA
    //  ("modo escribir", con lo que vas tecleando), teclado QWERTY con
    //  acentos/simbolos y boton de cerrar. Todo lo de esta seccion v4.8
    //  (desplazar el contenido, boton de cerrar...) ya SOLO aplica a las
    //  paginas ajenas al juego (login OAuth de Discord), donde el IME del
    //  sistema sigue funcionando.
    //
    // v4.8 (paginas ajenas al juego):
    //  - KeyboardWebView pide al teclado el modo ACOPLADO normal (sin pantalla
    //    completa / "extract UI", que es lo que partia las teclas a izquierda y
    //    derecha) y la tecla Enter como "Hecho" en campos de una linea.
    //  - La ventana NO se redimensiona (redimensionar un WebView con el viewport
    //    virtual de patch.js obligaria al juego a recolocarlo todo): al abrir el
    //    teclado se DESPLAZA hacia arriba el contenido SOLO lo justo para que el
    //    campo enfocado quede visible, con animacion corta, y vuelve a su sitio
    //    al cerrar. Si el campo ya se ve, no se mueve nada.
    //  - Mientras el teclado esta abierto aparece un boton nativo de cerrar
    //    encima de el. Atras (gesto/boton) tambien lo cierra: lo maneja Android.
    // ======================================================================

    private fun dpi(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun onKeyboardInsets(insets: WindowInsets) {
        val ime = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (insets.isVisible(WindowInsets.Type.ime()))
                insets.getInsets(WindowInsets.Type.ime()).bottom else 0
        } else {
            legacyImeBottom(insets)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            cutoutRight = insets.displayCutout?.safeInsetRight ?: 0
        }
        val navR = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            insets.getInsets(WindowInsets.Type.navigationBars()).right
        } else {
            legacyNavRight(insets)
        }
        if (ime > 0 && isGamePage()) {
            // (v4.9.1) El IME del sistema se coló en el juego: cierre al
            // instante, sin desplazar el contenido ni mostrar el botón de
            // cerrar (eso es solo para páginas ajenas al juego).
            killSystemIme()
            if (imeBottom != 0) {
                imeBottom = 0
                updateKeyboardUi()
            }
            return
        }
        if (ime == imeBottom && navR == navRight) return
        imeBottom = ime
        navRight = navR
        updateKeyboardUi()
    }

    /** true mientras la página actual es del juego (IME de Android bloqueado). */
    private fun isGamePage(): Boolean =
        ::webView.isInitialized && !webViewDead &&
            (webView as? KeyboardWebView)?.blockIme == true

    /**
     * (v4.9.1) Cierra el IME del sistema a la fuerza. Con reintentos: el
     * IME puede volver a asomar mientras Chromium termina de procesar el
     * toque (ocultar sin IME abierto es un no-op seguro).
     */
    private fun killSystemIme() {
        hideImeNow()
        hideSystemBars()
        val d = window.decorView
        d.postDelayed({ if (isGamePage()) hideImeNow() }, 250)
        d.postDelayed({ if (isGamePage()) hideImeNow() }, 700)
    }

    private fun hideImeNow() {
        if (!isGamePage()) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.decorView.windowInsetsController?.hide(WindowInsets.Type.ime())
            } else {
                @Suppress("DEPRECATION")
                (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                    .hideSoftInputFromWindow(webView.windowToken, 0)
            }
        } catch (_: Throwable) {
        }
    }

    @Suppress("DEPRECATION")
    private fun legacyNavRight(insets: WindowInsets): Int =
        maxOf(0, insets.systemWindowInsetRight - cutoutRight)

    // Android 7-10: no hay Type.ime(); el teclado se deduce de la diferencia
    // entre los insets del sistema y los estables (barras).
    @Suppress("DEPRECATION")
    private fun legacyImeBottom(insets: WindowInsets): Int {
        val extra = insets.systemWindowInsetBottom - insets.stableInsetBottom
        return if (extra > outer.height * 0.15f) insets.systemWindowInsetBottom else 0
    }

    private fun updateKeyboardUi() {
        if (imeBottom > 0) {
            if (SHOW_KEYBOARD_CLOSE_BUTTON) {
                (keyboardButton.layoutParams as FrameLayout.LayoutParams).apply {
                    bottomMargin = imeBottom + dpi(KEYBOARD_BTN_BOTTOM_DP)
                    // Corrido a la izquierda: deja libre la zona de la barra de
                    // navegacion (que algunos moviles fuerzan a mostrarse con
                    // el teclado abierto) y no tapa botones del juego.
                    rightMargin = dpi(KEYBOARD_BTN_RIGHT_DP) + cutoutRight + navRight
                }
                keyboardButton.requestLayout()
                keyboardButton.visibility = View.VISIBLE
            }
            panContentForKeyboard()
            keepBarsHiddenWhileTyping()
        } else {
            keyboardButton.visibility = View.GONE
            content.animate().translationY(0f).setDuration(150).start()
            // El teclado pudo traer de vuelta las barras del sistema.
            window.decorView.post { hideSystemBars() }
        }
    }

    /**
     * Al abrir el teclado, Android suele traer de vuelta la barra de navegacion
     * (atras / inicio / recientes). Se vuelve a ocultar, con reintentos porque
     * el sistema puede mostrarla de nuevo mientras anima la entrada del teclado.
     */
    private fun keepBarsHiddenWhileTyping() {
        val d = window.decorView
        d.post { hideSystemBars() }
        d.postDelayed({ if (imeBottom > 0) hideSystemBars() }, 250)
        d.postDelayed({ if (imeBottom > 0) hideSystemBars() }, 700)
    }

    /** Sube el contenido solo lo necesario para que el campo enfocado no quede tapado. */
    private fun panContentForKeyboard() {
        if (webViewDead) return
        val js = "(function(){var e=document.activeElement;" +
            "if(!e||e===document.body||e===document.documentElement)return -1;" +
            "var r=e.getBoundingClientRect();return r.bottom/window.innerHeight;})()"
        webView.evaluateJavascript(js) { raw ->
            val h = outer.height
            val frac = raw?.toDoubleOrNull()
            if (h <= 0 || frac == null || frac < 0 || imeBottom <= 0) {
                content.animate().translationY(0f).setDuration(150).start()
                return@evaluateJavascript
            }
            val fieldBottom = frac * h                     // px, sin desplazamiento
            val visibleBottom = h - imeBottom - dpi(12)    // justo sobre el teclado
            val shift = (fieldBottom - visibleBottom).coerceIn(0.0, imeBottom.toDouble())
            content.animate().translationY(-shift.toFloat()).setDuration(150).start()
        }
    }

    /**
     * Cierra el teclado sin quitar el foco al campo (igual que el gesto Atras):
     * el texto escrito se conserva y el juego no recibe ningun "blur".
     */
    private fun hideKeyboard() {
        if (webViewDead) return
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(webView.windowToken, 0)
        hideSystemBars()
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
        // (v4.9) Atrás cierra primero el teclado nativo, sin navegar.
        if (nativeKeyboard.isShowing) {
            nativeKeyboard.dismiss(commitField = true)
            return
        }
        if (!webViewDead && webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }
}
