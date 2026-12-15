package com.ffta2.wrapper

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.text.InputType
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.webkit.WebView

/**
 * WebView que le pide al teclado (IME) un comportamiento "normal":
 *
 *  (v4.9) TECLADO NATIVO — doble comportamiento según la página:
 *
 *  1) Páginas del juego (ffta2.dev, [blockIme] = true):
 *     onCreateInputConnection() devuelve null y onCheckIsTextEditor()
 *     devuelve false (v4.9.1) → el IME de Android NUNCA se abre (ni GBoard
 *     ni Samsung ni el extract-UI a pantalla completa). En su lugar aparece
 *     el teclado propio de la app (NativeKeyboard.kt), que el puente JS
 *     abre al tocar un campo. Como respaldo, si el WebView pide conexión
 *     de teclado con blockIme=true y el teclado nativo no está abierto
 *     (puente aún no cargado), se dispara [onImeBlocked].
 *
 *     v4.9.1: onCheckIsTextEditor()=false se suma al null de siempre.
 *     Algunos Chromium/IME (GBoard/Samsung en OneUI) conseguían abrir el
 *     teclado del sistema aunque la conexión fuese null; decirle además
 *     al InputMethodManager que el WebView NO es un editor de texto cierra
 *     esa vía (el foco/tap ya ni intenta arrancar el IME). Si aún así
 *     asomara, MainActivity lo caza con el watchdog de onKeyboardInsets.
 *
 *  2) Otras páginas dentro del WebView (p.ej. el login OAuth de Discord):
 *     todo como en la v4.8: el IME del sistema se abre con las banderas de
 *     abajo. El puente del teclado nativo NO está inyectado en esos
 *     orígenes, así que sin el IME sería imposible hacer login.
 *
 *  Las banderas del caso 2 son las de siempre:
 *   - IME_FLAG_NO_EXTRACT_UI + IME_FLAG_NO_FULLSCREEN: en horizontal,
 *     Android/Samsung abría el teclado a PANTALLA COMPLETA ("extract UI"),
 *     con el campo copiado dentro y las teclas partidas a izquierda y
 *     derecha, sin botón de cerrar. Estas dos banderas son la vía oficial
 *     para que el teclado se muestre ACOPLADO abajo, en QWERTY normal.
 *   - Acción "Hecho" (IME_ACTION_DONE) en campos de una sola línea: la
 *     tecla Enter pasa a ser "Hecho ✓", el botón NATIVO del teclado para
 *     terminar. La página sigue recibiendo la tecla Enter, como siempre.
 *     Si la página pidió otra acción explícita, se respeta.
 */
class KeyboardWebView(context: Context) : WebView(context) {

    /** true = el IME de Android queda bloqueado (página del juego). */
    var blockIme = false

    /** Se dispara al pedir teclado con blockIme=true (abre el teclado nativo). */
    var onImeBlocked: (() -> Unit)? = null

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        if (blockIme) {
            // Juego: ni InputConnection ni IME. El teclado es NativeKeyboard.
            // (onCreateInputConnection corre en el hilo UI → seguro invocar.)
            onImeBlocked?.invoke()
            return null
        }

        val ic = super.onCreateInputConnection(outAttrs)

        outAttrs.imeOptions = outAttrs.imeOptions or
            EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_FLAG_NO_FULLSCREEN

        val isText = (outAttrs.inputType and InputType.TYPE_MASK_CLASS) == InputType.TYPE_CLASS_TEXT
        val isMultiline = (outAttrs.inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0
        if (ic != null && isText && !isMultiline) {
            val action = outAttrs.imeOptions and EditorInfo.IME_MASK_ACTION
            if (action == EditorInfo.IME_ACTION_UNSPECIFIED ||
                action == EditorInfo.IME_ACTION_NONE ||
                action == EditorInfo.IME_ACTION_GO
            ) {
                outAttrs.imeOptions =
                    (outAttrs.imeOptions and EditorInfo.IME_MASK_ACTION.inv()) or
                        EditorInfo.IME_ACTION_DONE
            }
        }
        return ic
    }

    /**
     * (v4.9.1) En el juego el WebView NO es un "editor de texto": el
     * InputMethodManager no intenta arrancar el IME al tocar/ganar foco.
     * Segunda vía de bloqueo, además del null de onCreateInputConnection
     * (cierra el agujero de algunos Chromium/IME que abrían igual; si aún
     * así asomara, el watchdog de MainActivity lo caza).
     */
    override fun onCheckIsTextEditor(): Boolean {
        if (blockIme) return false
        return super.onCheckIsTextEditor()
    }
}

/**
 * Boton nativo "ocultar teclado" (respaldo): un teclado puede no traer boton
 * de cerrar (Samsung en algunos modos). MainActivity lo muestra SOLO mientras
 * el teclado esta abierto, justo encima de el. Icono: teclado + chevron hacia
 * abajo, dibujado con Canvas (sin recursos).
 */
class KeyboardCloseButton(context: Context) : View(context) {

    private val d = resources.displayMetrics.density

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(225, 22, 26, 44)
    }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * d
        color = Color.argb(235, 255, 255, 255)
    }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * d
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.WHITE
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val rect = RectF()
    private val chevron = Path()

    init {
        contentDescription = "Cerrar teclado"
        isClickable = true
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w / 2f
        val cy = h / 2f
        val r = minOf(w, h) / 2f - ring.strokeWidth

        fill.alpha = if (isPressed) 255 else 225
        canvas.drawCircle(cx, cy, r, fill)
        canvas.drawCircle(cx, cy, r, ring)

        // Teclado (rectangulo redondeado + 2 filas de puntos)
        val kw = r * 1.05f
        val kh = r * 0.62f
        rect.set(cx - kw / 2f, cy - r * 0.58f, cx + kw / 2f, cy - r * 0.58f + kh)
        canvas.drawRoundRect(rect, 2f * d, 2f * d, line)
        val dr = 1.1f * d
        for (row in 0..1) {
            val y = rect.top + kh * (0.36f + 0.34f * row)
            for (i in 0..3) {
                canvas.drawCircle(rect.left + kw * (0.2f + 0.2f * i), y, dr, dot)
            }
        }

        // Chevron hacia abajo
        val cw = r * 0.46f
        val top = cy + r * 0.30f
        chevron.reset()
        chevron.moveTo(cx - cw, top)
        chevron.lineTo(cx, top + cw * 0.8f)
        chevron.lineTo(cx + cw, top)
        canvas.drawPath(chevron, line)
    }

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        invalidate()
    }
}
