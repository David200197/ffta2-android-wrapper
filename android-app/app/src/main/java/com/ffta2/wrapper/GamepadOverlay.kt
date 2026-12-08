package com.ffta2.wrapper

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.SystemClock
import android.view.GestureDetector
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.webkit.WebView
import android.widget.FrameLayout
import kotlin.math.hypot

/**
 * Mando virtual dibujado 100% en Kotlin (Canvas), encima del WebView.
 *
 *  - Burbuja blanca flotante (estilo AssistiveTouch): se arrastra y se pega al
 *    borde mas cercano. DOBLE TOQUE => activa el modo mando.
 *  - Modo mando:
 *      izquierda : Q W E / A S D  (cruz de movimiento, estilo teclado PC)
 *                  + Esc arriba-izquierda
 *      derecha   : 1..9 (teclado numerico) + boton tactil de clic derecho
 *      arriba-derecha : boton X => vuelve a la burbuja
 *  - Cada boton inyecta KeyEvents reales de teclado en el WebView (keydown /
 *    keyup con key + code correctos, como un PC). Multitouch: cada dedo es
 *    independiente, y deslizar por la cruz cambia de direccion sin soltar.
 *  - Todo toque que NO cae sobre un boton pasa al juego (el overlay no lo
 *    consume), asi se sigue pudiendo tocar el mapa/UI mientras el mando esta
 *    activo.
 */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
class GamepadOverlay(
    context: Context,
    private val webView: WebView
) : FrameLayout(context) {

    companion object {
        // ---- Ajustes de tamano / ergonomia (dp) ----
        private const val CELL_DP = 50f        // lado de cada boton
        private const val GAP_DP = 6f          // separacion entre botones
        private const val EDGE_DP = 28f        // margen lateral (curva del telefono)
        private const val TOP_DP = 10f         // margen superior (Esc / X)
        private const val BUBBLE_DP = 52f      // area tactil de la burbuja
        private const val BUBBLE_RADIUS_DP = 21f
        private const val CLOSE_DP = 44f       // area tactil del boton X
        private const val BUBBLE_EDGE_DP = 14f // margen de la burbuja al pegarse

        // Auto-repeat como un teclado de PC (solo teclas de movimiento).
        private const val REPEAT_DELAY_MS = 450L
        private const val REPEAT_EVERY_MS = 45L

        private const val PREFS = "gamepad"

        // Se instala una vez: recuerda donde toco el usuario por ultima vez
        // (en px CSS), para poder aplicar el clic derecho en ese punto.
        private val JS_HOOK = """
            (function(){
              if (window.__ffta2Hook) return;
              window.__ffta2Hook = 1;
              window.__ffta2Ptr = [innerWidth / 2, innerHeight / 2];
              var f = function(e){ window.__ffta2Ptr = [e.clientX, e.clientY]; };
              addEventListener('pointerdown', f, true);
              addEventListener('pointermove', f, true);
            })();
        """.trimIndent()

        // Clic derecho de raton en el ultimo punto tocado (mueve el puntero,
        // pulsa y suelta el boton 2 y lanza contextmenu).
        private val JS_RCLICK = """
            (function(){
              var p = window.__ffta2Ptr || [innerWidth / 2, innerHeight / 2];
              var x = p[0], y = p[1];
              var t = document.elementFromPoint(x, y) || document.body;
              function fire(type, btn, btns){
                var o = {bubbles:true, cancelable:true, composed:true, view:window,
                         clientX:x, clientY:y, screenX:x, screenY:y,
                         button:btn, buttons:btns, pointerId:1,
                         pointerType:'mouse', isPrimary:true};
                var ev = (type.indexOf('pointer') === 0) ? new PointerEvent(type, o) : new MouseEvent(type, o);
                t.dispatchEvent(ev);
              }
              fire('pointermove', -1, 0); fire('mousemove', -1, 0);
              fire('pointerdown', 2, 2);  fire('mousedown', 2, 2);
              fire('pointerup', 2, 0);    fire('mouseup', 2, 0);
              fire('contextmenu', 2, 0);
            })();
        """.trimIndent()
    }

    // ======================================================================
    // Modelo: teclas y celdas
    // ======================================================================

    /** scanCode = codigo evdev de Linux (Android lo usa para KeyboardEvent.code). */
    private class Key(
        val label: String,
        val keyCode: Int,
        val scanCode: Int,
        val repeat: Boolean = false,
        val slide: Boolean = false,
        val rightClick: Boolean = false
    )

    private class Cell(
        var key: Key,
        val col: Int,
        val row: Int,
        val colSpan: Int = 1,
        val rowSpan: Int = 1
    ) {
        val rect = RectF()
    }

    private val kEsc = Key("Esc", KeyEvent.KEYCODE_ESCAPE, 1)
    private val kQ = Key("Q", KeyEvent.KEYCODE_Q, 16)
    private val kW = Key("\u2191", KeyEvent.KEYCODE_W, 17, repeat = true, slide = true)
    private val kE = Key("E", KeyEvent.KEYCODE_E, 18)
    private val kA = Key("\u2190", KeyEvent.KEYCODE_A, 30, repeat = true, slide = true)
    private val kS = Key("\u2193", KeyEvent.KEYCODE_S, 31, repeat = true, slide = true)
    private val kD = Key("\u2192", KeyEvent.KEYCODE_D, 32, repeat = true, slide = true)
    private val kRClick = Key("R-Click", 0, 0, rightClick = true)

    // Modo MODERNO: flechas del teclado para moverse, W = esperar.
    private val kUp = Key("\u2191", KeyEvent.KEYCODE_DPAD_UP, 103, repeat = true, slide = true)
    private val kLeft = Key("\u2190", KeyEvent.KEYCODE_DPAD_LEFT, 105, repeat = true, slide = true)
    private val kDown = Key("\u2193", KeyEvent.KEYCODE_DPAD_DOWN, 108, repeat = true, slide = true)
    private val kRight = Key("\u2192", KeyEvent.KEYCODE_DPAD_RIGHT, 106, repeat = true, slide = true)
    private val kWait = Key("W", KeyEvent.KEYCODE_W, 17)

    // 1..9: KEYCODE_1 = KEYCODE_0 + 1 ; scancode de "1" = 2 ... "9" = 10
    private val digits: List<Key> = (1..9).map { n ->
        Key(n.toString(), KeyEvent.KEYCODE_0 + n, n + 1)
    }

    // ======================================================================
    // Inyeccion de teclas en el WebView
    // ======================================================================

    private val downTimes = HashMap<Key, Long>()
    private val repeaters = HashMap<Key, Runnable>()

    private fun sendKey(k: Key, action: Int, repeatCount: Int) {
        val now = SystemClock.uptimeMillis()
        val down = downTimes[k] ?: now
        val ev = KeyEvent(
            down, now, action, k.keyCode, repeatCount,
            0,                              // metaState
            KeyCharacterMap.VIRTUAL_KEYBOARD,
            k.scanCode,
            0,                              // flags
            InputDevice.SOURCE_KEYBOARD
        )
        webView.dispatchKeyEvent(ev)
    }

    private fun pressKey(k: Key) {
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        if (k.rightClick) {
            webView.evaluateJavascript(JS_HOOK, null)
            webView.evaluateJavascript(JS_RCLICK, null)
            return
        }
        webView.requestFocus()
        downTimes[k] = SystemClock.uptimeMillis()
        sendKey(k, KeyEvent.ACTION_DOWN, 0)
        if (k.repeat) {
            var n = 0
            val r = object : Runnable {
                override fun run() {
                    n++
                    sendKey(k, KeyEvent.ACTION_DOWN, n)
                    postDelayed(this, REPEAT_EVERY_MS)
                }
            }
            repeaters[k] = r
            postDelayed(r, REPEAT_DELAY_MS)
        }
    }

    private fun releaseKey(k: Key) {
        if (k.rightClick) return
        repeaters.remove(k)?.let { removeCallbacks(it) }
        sendKey(k, KeyEvent.ACTION_UP, 0)
        downTimes.remove(k)
    }

    // ======================================================================
    // Vistas
    // ======================================================================

    private fun dp(v: Float): Float = v * resources.displayMetrics.density

    // Celdas de la cruz izquierda. Su tecla cambia segun el modo (clasico/moderno).
    // Distribucion estilo teclado PC: Q W E arriba / A S D abajo.
    private val cQ = Cell(kQ, 0, 0)
    private val cUp = Cell(kW, 1, 0)
    private val cWait = Cell(kE, 2, 0)
    private val cLeft = Cell(kA, 0, 1)
    private val cDown = Cell(kS, 1, 1)
    private val cRight = Cell(kD, 2, 1)

    private val leftPad = PadView(
        3, 2, allowSlide = true,
        cells = listOf(cQ, cUp, cWait, cLeft, cDown, cRight)
    )

    private val rightPad = PadView(
        4, 3, allowSlide = false,
        cells = listOf(Cell(kRClick, 0, 0, rowSpan = 3)) +
            digits.mapIndexed { i, k -> Cell(k, 1 + i % 3, i / 3) }
    )

    private val escPad = PadView(1, 1, allowSlide = false, cells = listOf(Cell(kEsc, 0, 0)))
    private val closeBtn = CloseButton()
    private val modeSwitch = ModeSwitch()
    private val bubble = Bubble()

    private val controls: List<View> = listOf(leftPad, rightPad, escPad, closeBtn, modeSwitch)

    /** false = CLASICO (WASD, esperar = E) ; true = MODERNO (flechas, esperar = W). */
    private var modern = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        .getBoolean("modern", false)

    var isGamepadOn = false
        private set

    private var insetL = 0
    private var insetR = 0

    init {
        clipChildren = false
        clipToPadding = false

        val wrap = LayoutParams.WRAP_CONTENT
        addView(leftPad, LayoutParams(wrap, wrap))
        addView(rightPad, LayoutParams(wrap, wrap))
        addView(escPad, LayoutParams(wrap, wrap))
        addView(closeBtn, LayoutParams(dp(CLOSE_DP).toInt(), dp(CLOSE_DP).toInt()))
        addView(modeSwitch, LayoutParams(dp(150f).toInt(), dp(30f).toInt()))
        addView(bubble, LayoutParams(dp(BUBBLE_DP).toInt(), dp(BUBBLE_DP).toInt()))

        controls.forEach { it.visibility = GONE }
        applyMode()
        applyMargins()
    }

    // ---- Modo clasico / moderno ----

    private fun applyMode() {
        cUp.key = if (modern) kUp else kW
        cLeft.key = if (modern) kLeft else kA
        cDown.key = if (modern) kDown else kS
        cRight.key = if (modern) kRight else kD
        cWait.key = if (modern) kWait else kE
        leftPad.invalidate()
        modeSwitch.invalidate()
    }

    private fun setModern(value: Boolean) {
        if (value == modern) return
        leftPad.cancelAll()          // soltar lo que estuviera pulsado con las teclas del modo anterior
        modern = value
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("modern", value).apply()
        applyMode()
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
    }

    // ---- Margenes (respetan notch / cutout lateral + curva del telefono) ----

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            insets.displayCutout?.let {
                insetL = it.safeInsetLeft
                insetR = it.safeInsetRight
            }
        }
        applyMargins()
        return super.onApplyWindowInsets(insets)
    }

    private fun applyMargins() {
        val edge = dp(EDGE_DP).toInt()
        val top = dp(TOP_DP).toInt()

        val leftPadHeight = 2 * dp(CELL_DP) + dp(GAP_DP)
        val modeSwitchHeight = dp(30f)

        (leftPad.layoutParams as LayoutParams).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            leftMargin = edge + insetL
            topMargin = 0
            bottomMargin = 0
        }

        // Queda justo encima del pad de movimiento, ahora centrado verticalmente.
        (modeSwitch.layoutParams as LayoutParams).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            leftMargin = edge + insetL
            topMargin = 0
            bottomMargin = (leftPadHeight / 2f + dp(8f) + modeSwitchHeight / 2f).toInt()
        }

        (rightPad.layoutParams as LayoutParams).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            rightMargin = edge + insetR
            topMargin = 0
            bottomMargin = 0
        }

        (escPad.layoutParams as LayoutParams).apply {
            gravity = Gravity.TOP or Gravity.START
            leftMargin = edge + insetL
            topMargin = top
        }

        // Boton X: borde superior derecho, un poco por debajo del borde.
        (closeBtn.layoutParams as LayoutParams).apply {
            gravity = Gravity.TOP or Gravity.END
            rightMargin = edge + insetR
            topMargin = top + dp(8f).toInt()
            bottomMargin = 0
        }

        requestLayout()
    }

    // ---- Activar / desactivar el modo mando ----

    fun setGamepadActive(on: Boolean) {
        if (on == isGamepadOn) return
        isGamepadOn = on
        if (on) {
            webView.evaluateJavascript(JS_HOOK, null)
            bubble.visibility = GONE
            controls.forEach {
                it.animate().cancel()
                it.alpha = 0f
                it.visibility = VISIBLE
                it.animate().alpha(1f).setDuration(160).start()
            }
        } else {
            releaseAll()
            controls.forEach {
                it.animate().cancel()
                it.animate().alpha(0f).setDuration(120).withEndAction {
                    if (!isGamepadOn) it.visibility = GONE
                }.start()
            }
            bubble.visibility = VISIBLE
            bubble.wake()
        }
    }

    /** Suelta todas las teclas (llamar en onPause / al desactivar). */
    fun releaseAll() {
        leftPad.cancelAll()
        rightPad.cancelAll()
        escPad.cancelAll()
        // Red de seguridad: cualquier tecla que se hubiera quedado "pulsada".
        downTimes.keys.toList().forEach { releaseKey(it) }
    }

    // ---- Posicion de la burbuja ----

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        placeBubble()
    }

    private fun placeBubble() {
        if (width == 0 || height == 0) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val side = prefs.getFloat("side", 1f)    // 0 = izquierda, 1 = derecha
        val fy = prefs.getFloat("fy", 0.35f)
        val size = dp(BUBBLE_DP)
        val e = dp(BUBBLE_EDGE_DP)
        bubble.x = if (side < 0.5f) e + insetL else width - size - e - insetR
        bubble.y = (fy * (height - size)).coerceIn(dp(8f), (height - size - dp(8f)).coerceAtLeast(dp(8f)))
    }

    // ======================================================================
    // Burbuja flotante
    // ======================================================================

    private inner class Bubble : View(context) {
        private val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(70, 0, 0, 0) }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(240, 255, 255, 255) }
        private val core = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(60, 90, 100, 130) }
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1.5f)
            color = Color.argb(110, 110, 120, 150)
        }

        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private var downRawX = 0f
        private var downRawY = 0f
        private var startX = 0f
        private var startY = 0f
        private var moved = false

        private val fade = Runnable { animate().alpha(0.45f).setDuration(300).start() }

        private val detector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true
            override fun onDoubleTapEvent(e: MotionEvent): Boolean {
                if (e.actionMasked == MotionEvent.ACTION_UP && !moved) {
                    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    setGamepadActive(true)
                }
                return true
            }
        })

        init {
            alpha = 0.45f
        }

        fun wake() {
            animate().cancel()
            alpha = 1f
            removeCallbacks(fade)
            postDelayed(fade, 2500)
        }

        override fun onDraw(c: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val r = dp(BUBBLE_RADIUS_DP)
            c.drawCircle(cx, cy + dp(1f), r + dp(3f), halo)
            c.drawCircle(cx, cy, r, fill)
            c.drawCircle(cx, cy, r, ring)
            c.drawCircle(cx, cy, r * 0.45f, core)
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            val parentView = parent as? ViewGroup ?: return false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    animate().cancel()
                    removeCallbacks(fade)
                    alpha = 1f
                    downRawX = e.rawX
                    downRawY = e.rawY
                    startX = x
                    startY = y
                    moved = false
                    parentView.requestDisallowInterceptTouchEvent(true)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downRawX
                    val dy = e.rawY - downRawY
                    if (!moved && hypot(dx, dy) > slop) moved = true
                    if (moved) {
                        x = (startX + dx).coerceIn(0f, (parentView.width - width).toFloat())
                        y = (startY + dy).coerceIn(0f, (parentView.height - height).toFloat())
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (moved) snapToEdge(parentView)
                    postDelayed(fade, 2500)
                }
            }
            detector.onTouchEvent(e)
            return true
        }

        /** Se pega al borde lateral mas cercano (como AssistiveTouch) y guarda la posicion. */
        private fun snapToEdge(p: View) {
            val e = dp(BUBBLE_EDGE_DP)
            val toLeft = x + width / 2f < p.width / 2f
            val tx = if (toLeft) e + insetL else p.width - width - e - insetR
            val maxY = (p.height - height - dp(8f)).coerceAtLeast(dp(8f))
            val ty = y.coerceIn(dp(8f), maxY)
            animate().x(tx).y(ty).setDuration(180).start()

            val span = (p.height - height).toFloat().coerceAtLeast(1f)
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putFloat("side", if (toLeft) 0f else 1f)
                .putFloat("fy", (ty / span).coerceIn(0f, 1f))
                .apply()
        }
    }

    // ======================================================================
    // Switch Clasico / Moderno
    // ======================================================================

    private inner class ModeSwitch : View(context) {
        private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(175, 12, 18, 34) }
        private val sel = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(235, 95, 150, 255) }
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1.5f)
            color = Color.argb(200, 150, 185, 255)
        }
        private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
            textSize = dp(12f)
        }

        override fun onDraw(c: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val r = h / 2f
            val m = dp(2.5f)
            val half = w / 2f
            val outer = RectF(0f, 0f, w, h)
            c.drawRoundRect(outer, r, r, bg)
            val selRect = if (modern) RectF(half, m, w - m, h - m) else RectF(m, m, half, h - m)
            c.drawRoundRect(selRect, r - m, r - m, sel)
            c.drawRoundRect(outer, r, r, ring)
            val ty = h / 2f - (txt.descent() + txt.ascent()) / 2f
            c.drawText("Cl\u00e1sico", half / 2f, ty, txt)
            c.drawText("Moderno", half + half / 2f, ty, txt)
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> parent?.requestDisallowInterceptTouchEvent(true)
                MotionEvent.ACTION_UP -> setModern(e.x >= width / 2f)
            }
            return true
        }
    }

    // ======================================================================
    // Boton X (desactivar mando)
    // ======================================================================

    private inner class CloseButton : View(context) {
        private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(170, 12, 18, 34) }
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1.5f)
            color = Color.argb(200, 150, 185, 255)
        }
        private val cross = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2.5f)
            strokeCap = Paint.Cap.ROUND
            color = Color.WHITE
        }

        init {
            isClickable = true
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                setGamepadActive(false)
            }
        }

        override fun onDraw(c: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val r = dp(16f)
            c.drawCircle(cx, cy, r, bg)
            c.drawCircle(cx, cy, r, ring)
            val d = dp(6f)
            c.drawLine(cx - d, cy - d, cx + d, cy + d, cross)
            c.drawLine(cx - d, cy + d, cx + d, cy - d, cross)
        }
    }

    // ======================================================================
    // Panel de botones (multitouch)
    // ======================================================================

    private inner class PadView(
        private val cols: Int,
        private val rows: Int,
        private val allowSlide: Boolean,
        private val cells: List<Cell>
    ) : View(context) {

        private val cellPx = dp(CELL_DP)
        private val gapPx = dp(GAP_DP)
        private val radius = dp(10f)

        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(125, 40, 70, 140) }
        private val fillOn = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(230, 95, 150, 255) }
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1.5f)
            color = Color.argb(200, 150, 185, 255)
        }
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
            setShadowLayer(dp(2f), 0f, dp(1f), Color.BLACK)
        }

        private val active = HashMap<Int, Cell>()   // pointerId -> celda pulsada
        private val slideIds = HashSet<Int>()       // dedos que pueden deslizar entre direcciones

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val w = cols * cellPx + (cols - 1) * gapPx
            val h = rows * cellPx + (rows - 1) * gapPx
            setMeasuredDimension(w.toInt(), h.toInt())
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            for (c in cells) {
                val l = c.col * (cellPx + gapPx)
                val t = c.row * (cellPx + gapPx)
                c.rect.set(
                    l, t,
                    l + c.colSpan * cellPx + (c.colSpan - 1) * gapPx,
                    t + c.rowSpan * cellPx + (c.rowSpan - 1) * gapPx
                )
            }
        }

        override fun onDraw(c: Canvas) {
            val pressed = active.values.toSet()
            for (cell in cells) {
                val on = cell in pressed
                c.drawRoundRect(cell.rect, radius, radius, if (on) fillOn else fill)
                c.drawRoundRect(cell.rect, radius, radius, stroke)

                val label = cell.key.label
                text.textSize = when {
                    label.length > 3 -> dp(13f)
                    label.length == 1 && label[0].code > 0x2000 -> dp(24f) // flechas
                    else -> dp(18f)
                }
                val ty = cell.rect.centerY() - (text.descent() + text.ascent()) / 2f
                c.drawText(label, cell.rect.centerX(), ty, text)
            }
        }

        /** Hit-test con holgura de medio hueco: los huecos entre botones no "pierden" el toque. */
        private fun hit(x: Float, y: Float): Cell? {
            val s = gapPx / 2f
            return cells.firstOrNull {
                x >= it.rect.left - s && x <= it.rect.right + s &&
                    y >= it.rect.top - s && y <= it.rect.bottom + s
            }
        }

        private fun grab(id: Int, cell: Cell) {
            active[id] = cell
            pressKey(cell.key)
            invalidate()
        }

        private fun drop(id: Int) {
            active.remove(id)?.let {
                releaseKey(it.key)
                invalidate()
            }
        }

        fun cancelAll() {
            active.keys.toList().forEach { drop(it) }
            slideIds.clear()
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                    val i = e.actionIndex
                    val id = e.getPointerId(i)
                    parent?.requestDisallowInterceptTouchEvent(true)
                    if (allowSlide) slideIds.add(id)
                    hit(e.getX(i), e.getY(i))?.let { grab(id, it) }
                }
                MotionEvent.ACTION_MOVE -> {
                    for (i in 0 until e.pointerCount) {
                        val id = e.getPointerId(i)
                        val cur = hit(e.getX(i), e.getY(i))
                        val old = active[id]
                        if (cur !== old) {
                            if (old != null) drop(id)
                            if (cur != null && cur.key.slide && id in slideIds) grab(id, cur)
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                    val id = e.getPointerId(e.actionIndex)
                    drop(id)
                    slideIds.remove(id)
                }
                MotionEvent.ACTION_CANCEL -> cancelAll()
            }
            return true
        }
    }
}