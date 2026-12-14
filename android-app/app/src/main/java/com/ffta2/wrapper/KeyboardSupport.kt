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
 * WebView que le pide al teclado (IME) un comportamiento "normal" (v4.8):
 *
 *  1) IME_FLAG_NO_EXTRACT_UI + IME_FLAG_NO_FULLSCREEN
 *     En horizontal, Android/Samsung abre el teclado en modo PANTALLA COMPLETA
 *     ("extract UI"): el campo de texto se copia DENTRO del teclado, en el
 *     centro, con las teclas partidas a izquierda y derecha, y sin boton de
 *     cerrar. Estas dos banderas son la via oficial para que el teclado se
 *     muestre ACOPLADO abajo, con su disposicion QWERTY normal, dejando ver el
 *     campo real del juego.
 *
 *  2) Accion "Hecho" (IME_ACTION_DONE)
 *     En campos de una sola linea, la tecla Enter del teclado pasa a ser
 *     "Hecho ✓": es el boton NATIVO del propio teclado para terminar y
 *     cerrarlo. La pagina sigue recibiendo la tecla Enter, como siempre.
 *     Si la pagina pidio otra accion explicita (enterkeyhint="search", "next",
 *     "send"...) se respeta.
 */
class KeyboardWebView(context: Context) : WebView(context) {

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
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
