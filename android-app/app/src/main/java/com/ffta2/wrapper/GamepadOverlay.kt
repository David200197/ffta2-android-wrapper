package com.ffta2.wrapper

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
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
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Mando virtual dibujado 100% en Kotlin (Canvas), encima del WebView.
 *
 *  - Burbuja blanca flotante (estilo AssistiveTouch): se arrastra LIBREMENTE y
 *    se queda donde la sueltes. DOBLE TOQUE => abre el menu radial.
 *  - Menu radial (aparece donde estaba la burbuja):
 *      centro   : joystick de movimiento (8 direcciones, Classic/Modern)
 *      alrededor: ESC / ATK (1) / ENTER (enter) / DCLICK (raton der.) /
 *                 GAMEPAD (abre el mando clasico) / ? (ayuda) / X (volver)
 *  - Mando clasico (opcional, se abre desde el radial con el icono D-pad):
 *      izquierda : Q W E / A S D  (o flechas en modo Modern) + Esc
 *      derecha   : 1..9 + ENTER  (antes era R-Click)
 *      arriba-derecha : X => vuelve a la burbuja
 *  - Cada boton inyecta KeyEvents reales en el WebView. Multitouch por dedo.
 *    Todo toque que NO cae sobre un boton/joystick pasa al juego.
 *
 *  NOTA: la tecla ESC se despacha como KeyboardEvent sintetico en JS (no como
 *  KeyEvent nativo) para evitar que Android / WebView consuman el ESC y
 *  cierren la app. Asi el juego recibe un "ESC de teclado" normal.
 */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
class GamepadOverlay(
    context: Context,
    private val webView: WebView
) : FrameLayout(context) {

    companion object {
        // ---- Ajustes de tamano / ergonomia (dp) ----
        private const val CELL_DP = 50f
        private const val GAP_DP = 6f
        private const val EDGE_DP = 28f
        private const val TOP_DP = 10f
        private const val BUBBLE_DP = 52f
        private const val BUBBLE_RADIUS_DP = 21f
        private const val CLOSE_DP = 44f
        private const val BUBBLE_EDGE_DP = 14f

        private const val REPEAT_DELAY_MS = 450L
        private const val REPEAT_EVERY_MS = 45L

        private const val PREFS = "gamepad"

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
    // Modelo: teclas, celdas, botones del radial
    // ======================================================================

    private class Key(
        val label: String,
        val keyCode: Int,
        val scanCode: Int,
        val repeat: Boolean = false,
        val slide: Boolean = false,
        val rightClick: Boolean = false,
        /**
         * Si != null, en vez de despachar un KeyEvent nativo, se despacha un
         * KeyboardEvent sintetico en JS con key/code = jsEventKey. Se usa para
         * ESC porque el pipeline nativo de Android/WebView se lo come.
         */
        val jsEventKey: String? = null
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

    // Declaraciones movidas FUERA de RadialMenu (arregla "Enum class is not allowed here").
    private enum class Act { ESC, ATK, ENTER, DCLICK, GAMEPAD, HELP, CLOSE }
    private class Btn(val act: Act, val label: String, val angleDeg: Float)

    // ESC va por JS para que no lo consuma Android/WebView y cierre la app.
    private val kEsc = Key("Esc", KeyEvent.KEYCODE_ESCAPE, 1, jsEventKey = "Escape")

    private val kQ = Key("Q", KeyEvent.KEYCODE_Q, 16)
    private val kW = Key("\u2191", KeyEvent.KEYCODE_W, 17, repeat = true, slide = true)
    private val kE = Key("E", KeyEvent.KEYCODE_E, 18)
    private val kA = Key("\u2190", KeyEvent.KEYCODE_A, 30, repeat = true, slide = true)
    private val kS = Key("\u2193", KeyEvent.KEYCODE_S, 31, repeat = true, slide = true)
    private val kD = Key("\u2192", KeyEvent.KEYCODE_D, 32, repeat = true, slide = true)

    // ENTER para el mando clasico (sustituye al antiguo R-Click).
    private val kEnter = Key("\u21B5", KeyEvent.KEYCODE_ENTER, 28)
    // Key virtual para el boton DCLICK del menu radial.
    private val kRClick = Key("R-Click", 0, 0, rightClick = true)

    private val kUp = Key("\u2191", KeyEvent.KEYCODE_DPAD_UP, 103, repeat = true, slide = true)
    private val kLeft = Key("\u2190", KeyEvent.KEYCODE_DPAD_LEFT, 105, repeat = true, slide = true)
    private val kDown = Key("\u2193", KeyEvent.KEYCODE_DPAD_DOWN, 108, repeat = true, slide = true)
    private val kRight = Key("\u2192", KeyEvent.KEYCODE_DPAD_RIGHT, 106, repeat = true, slide = true)
    private val kWait = Key("W", KeyEvent.KEYCODE_W, 17)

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
            0,
            KeyCharacterMap.VIRTUAL_KEYBOARD,
            k.scanCode,
            0,
            InputDevice.SOURCE_KEYBOARD
        )
        webView.dispatchKeyEvent(ev)
    }

    /** Devuelve el JS que despacha un KeyboardEvent sintetico en el DOM del juego. */
    private fun jsKeyboardEvent(type: String, keyName: String, keyCode: Int): String = """
        (function(){
          var t = document.activeElement || document.body || document.documentElement;
          var e = new KeyboardEvent('$type', {
            bubbles: true, cancelable: true, composed: true,
            key: '$keyName', code: '$keyName'
          });
          try {
            Object.defineProperty(e, 'keyCode', { get: function(){ return $keyCode; } });
            Object.defineProperty(e, 'which',   { get: function(){ return $keyCode; } });
          } catch (ex) {}
          t.dispatchEvent(e);
        })();
    """.trimIndent()

    private fun pressKey(k: Key, haptic: Boolean = true) {
        if (haptic) performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        if (k.rightClick) {
            webView.evaluateJavascript(JS_HOOK, null)
            webView.evaluateJavascript(JS_RCLICK, null)
            return
        }
        if (k.jsEventKey != null) {
            // ESC (u otras teclas "problematicas"): solo por JS, sin pipeline nativo.
            webView.evaluateJavascript(jsKeyboardEvent("keydown", k.jsEventKey, k.keyCode), null)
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
        if (k.jsEventKey != null) {
            webView.evaluateJavascript(jsKeyboardEvent("keyup", k.jsEventKey, k.keyCode), null)
            return
        }
        repeaters.remove(k)?.let { removeCallbacks(it) }
        sendKey(k, KeyEvent.ACTION_UP, 0)
        downTimes.remove(k)
    }

    // ======================================================================
    // Vistas
    // ======================================================================

    private fun dp(v: Float): Float = v * resources.displayMetrics.density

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

    // El mando clasico ahora usa ENTER en lugar de R-Click.
    private val rightPad = PadView(
        4, 3, allowSlide = false,
        cells = listOf(Cell(kEnter, 0, 0, rowSpan = 3)) +
            digits.mapIndexed { i, k -> Cell(k, 1 + i % 3, i / 3) }
    )

    private val escPad = PadView(1, 1, allowSlide = false, cells = listOf(Cell(kEsc, 0, 0)))
    private val closeBtn = CloseButton()
    private val modeSwitch = ModeSwitch()
    private val bubble = Bubble()
    private val radialMenu = RadialMenu()
    private val helpView = HelpView()

    private val controls: List<View> = listOf(leftPad, rightPad, escPad, closeBtn, modeSwitch)

    private var modern = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        .getBoolean("modern", false)

    var isGamepadOn = false
        private set

    private var isRadialOn = false
    private var isHelpOn = false

    private var insetL = 0
    private var insetR = 0

    init {
        clipChildren = false
        clipToPadding = false

        val wrap = LayoutParams.WRAP_CONTENT
        val full = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)

        addView(leftPad, LayoutParams(wrap, wrap))
        addView(rightPad, LayoutParams(wrap, wrap))
        addView(escPad, LayoutParams(wrap, wrap))
        addView(closeBtn, LayoutParams(dp(CLOSE_DP).toInt(), dp(CLOSE_DP).toInt()))
        addView(modeSwitch, LayoutParams(dp(150f).toInt(), dp(30f).toInt()))
        addView(bubble, LayoutParams(dp(BUBBLE_DP).toInt(), dp(BUBBLE_DP).toInt()))
        addView(radialMenu, full)
        addView(helpView, full)

        controls.forEach { it.visibility = GONE }
        radialMenu.visibility = GONE
        helpView.visibility = GONE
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
        radialMenu.invalidate()
    }

    private fun setModern(value: Boolean) {
        if (value == modern) return
        leftPad.cancelAll()
        radialMenu.cancelAll()
        modern = value
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("modern", value).apply()
        applyMode()
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
    }

    // ---- Margenes (respetan notch / cutout lateral) ----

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
            topMargin = 0; bottomMargin = 0
        }
        (modeSwitch.layoutParams as LayoutParams).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            leftMargin = edge + insetL
            topMargin = 0
            bottomMargin = (leftPadHeight / 2f + dp(8f) + modeSwitchHeight / 2f).toInt()
        }
        (rightPad.layoutParams as LayoutParams).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            rightMargin = edge + insetR
            topMargin = 0; bottomMargin = 0
        }
        (escPad.layoutParams as LayoutParams).apply {
            gravity = Gravity.TOP or Gravity.START
            leftMargin = edge + insetL
            topMargin = top
        }
        (closeBtn.layoutParams as LayoutParams).apply {
            gravity = Gravity.TOP or Gravity.END
            rightMargin = edge + insetR
            topMargin = top + dp(8f).toInt()
            bottomMargin = 0
        }
        requestLayout()
    }

    // ---- Transiciones entre estados ----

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
            if (!isRadialOn && !isHelpOn) {
                bubble.visibility = VISIBLE
                bubble.wake()
            }
        }
    }

    private fun setRadialActive(on: Boolean) {
        if (on == isRadialOn) return
        isRadialOn = on
        if (on) {
            if (isGamepadOn) setGamepadActive(false)
            releaseAll()
            bubble.visibility = GONE
            val cx = bubble.x + bubble.width / 2f
            val cy = bubble.y + bubble.height / 2f
            radialMenu.positionAt(cx, cy)
            radialMenu.visibility = VISIBLE
            radialMenu.alpha = 0f
            radialMenu.animate().alpha(1f).setDuration(160).start()
            webView.evaluateJavascript(JS_HOOK, null)
        } else {
            radialMenu.cancelAll()
            radialMenu.animate().alpha(0f).setDuration(120).withEndAction {
                if (!isRadialOn) radialMenu.visibility = GONE
            }.start()
            if (!isGamepadOn && !isHelpOn) {
                bubble.visibility = VISIBLE
                bubble.wake()
            }
        }
    }

    private fun openOldGamepad() {
        radialMenu.cancelAll()
        isRadialOn = false
        radialMenu.visibility = GONE
        bubble.visibility = GONE
        setGamepadActive(true)
    }

    private fun showHelp() {
        isHelpOn = true
        helpView.visibility = VISIBLE
        helpView.alpha = 0f
        helpView.animate().alpha(1f).setDuration(180).start()
    }

    private fun hideHelp() {
        isHelpOn = false
        helpView.animate().alpha(0f).setDuration(150).withEndAction {
            if (!isHelpOn) helpView.visibility = GONE
        }.start()
    }

    fun releaseAll() {
        leftPad.cancelAll()
        rightPad.cancelAll()
        escPad.cancelAll()
        radialMenu.cancelAll()
        downTimes.keys.toList().forEach { releaseKey(it) }
    }

    // ---- Posicion de la burbuja (libre, sin snap a bordes) ----

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        placeBubble()
    }

    private fun placeBubble() {
        if (width == 0 || height == 0) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val size = dp(BUBBLE_DP)
        val m = dp(4f)
        val bx = prefs.getFloat("bx", Float.NaN)
        val by = prefs.getFloat("by", Float.NaN)
        val defaultX = width - size - dp(BUBBLE_EDGE_DP)
        val defaultY = 0.35f * (height - size)
        val maxX = (width - size - m).coerceAtLeast(m)
        val maxY = (height - size - m).coerceAtLeast(m)
        bubble.x = (if (bx.isNaN()) defaultX else bx).coerceIn(m, maxX)
        bubble.y = (if (by.isNaN()) defaultY else by).coerceIn(m, maxY)
    }

    // ======================================================================
    // Burbuja flotante (libre, doble toque abre el radial)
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
                    setRadialActive(true)
                }
                return true
            }
        })

        init { alpha = 0.45f }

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
                    if (moved) savePosition()
                    postDelayed(fade, 2500)
                }
            }
            detector.onTouchEvent(e)
            return true
        }

        private fun savePosition() {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putFloat("bx", x)
                .putFloat("by", y)
                .apply()
        }
    }

    // ======================================================================
    // Menu radial (joystick central + 7 botones alrededor)
    // ======================================================================

    private inner class RadialMenu : View(context) {

        private val centerRadius = dp(58f)
        private val buttonRadius = dp(26f)
        private val ringRadius = dp(112f)
        private val totalRadius = ringRadius + buttonRadius

        // 7 botones equiespaciados, empezando por arriba (-90°) y en sentido horario.
        private val buttons = listOf(
            Btn(Act.ESC,     "ESC",   -90f),
            Btn(Act.ATK,     "ATK",   -90f + 360f / 7f),
            Btn(Act.ENTER,   "\u21B5", -90f + 2 * 360f / 7f),
            Btn(Act.DCLICK,  "",      -90f + 3 * 360f / 7f),
            Btn(Act.GAMEPAD, "",      -90f + 4 * 360f / 7f),
            Btn(Act.HELP,    "?",     -90f + 5 * 360f / 7f),
            Btn(Act.CLOSE,   "\u2715", -90f + 6 * 360f / 7f)
        )

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(85, 0, 0, 0) }
        private val padFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(150, 40, 70, 140) }
        private val padRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1.5f)
            color = Color.argb(200, 150, 185, 255)
        }
        private val knobFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(230, 95, 150, 255) }
        private val knobRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2f)
            color = Color.argb(230, 180, 210, 255)
        }
        private val btnFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(205, 25, 40, 70) }
        private val btnFillOn = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(245, 95, 150, 255) }
        private val btnRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1.5f)
            color = Color.argb(200, 150, 185, 255)
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
            setShadowLayer(dp(2f), 0f, dp(1f), Color.BLACK)
        }
        private val iconStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1.8f)
            color = Color.WHITE
        }
        private val iconFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(190, 200, 220, 255) }

        private var menuCx = 0f
        private var menuCy = 0f
        private var pendingCx = -1f
        private var pendingCy = -1f

        private val pointerButtons = HashMap<Int, Btn>()
        private val joyKeys = HashMap<Int, MutableSet<Key>>()
        private var joyPointerId = -1
        private var joyDx = 0f
        private var joyDy = 0f

        fun positionAt(bx: Float, by: Float) {
            pendingCx = bx
            pendingCy = by
            if (width > 0 && height > 0) applyPending()
        }

        private fun applyPending() {
            if (pendingCx < 0) return
            val m = dp(8f)
            val minX = totalRadius + m
            val maxX = (width - totalRadius - m).coerceAtLeast(minX)
            val minY = totalRadius + m
            val maxY = (height - totalRadius - m).coerceAtLeast(minY)
            menuCx = pendingCx.coerceIn(minX, maxX)
            menuCy = pendingCy.coerceIn(minY, maxY)
            invalidate()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            applyPending()
        }

        private fun btnCenter(btn: Btn): Pair<Float, Float> {
            val rad = Math.toRadians(btn.angleDeg.toDouble())
            return (menuCx + ringRadius * cos(rad).toFloat()) to
                (menuCy + ringRadius * sin(rad).toFloat())
        }

        override fun onDraw(c: Canvas) {
            val cx = menuCx
            val cy = menuCy

            c.drawCircle(cx, cy, totalRadius + dp(8f), bgPaint)

            c.drawCircle(cx, cy, centerRadius, padFill)
            c.drawCircle(cx, cy, centerRadius, padRing)
            drawDirArrows(c, cx, cy)

            val knobR = centerRadius * 0.35f
            if (joyPointerId != -1) {
                val maxDist = centerRadius * 0.55f
                val dist = hypot(joyDx, joyDy)
                val f = if (dist > maxDist) maxDist / dist else 1f
                val kx = cx + joyDx * f
                val ky = cy + joyDy * f
                c.drawCircle(kx, ky, knobR, knobFill)
                c.drawCircle(kx, ky, knobR, knobRing)
            } else {
                c.drawCircle(cx, cy, knobR, knobFill)
                c.drawCircle(cx, cy, knobR, knobRing)
            }

            for (btn in buttons) {
                val (bx, by) = btnCenter(btn)
                val pressed = pointerButtons.values.any { it === btn }
                c.drawCircle(bx, by, buttonRadius, if (pressed) btnFillOn else btnFill)
                c.drawCircle(bx, by, buttonRadius, btnRing)
                when (btn.act) {
                    Act.DCLICK -> drawMouseIcon(c, bx, by, buttonRadius)
                    Act.GAMEPAD -> drawDpadIcon(c, bx, by, buttonRadius)
                    else -> drawLabel(c, btn.label, bx, by, buttonRadius)
                }
            }
        }

        private fun drawDirArrows(c: Canvas, cx: Float, cy: Float) {
            val s = centerRadius * 0.7f
            val t = dp(3.5f)
            val p = Path()
            p.moveTo(cx, cy - s); p.lineTo(cx - t, cy - s + t * 1.5f); p.lineTo(cx + t, cy - s + t * 1.5f); p.close()
            c.drawPath(p, arrowPaint)
            p.reset()
            p.moveTo(cx, cy + s); p.lineTo(cx - t, cy + s - t * 1.5f); p.lineTo(cx + t, cy + s - t * 1.5f); p.close()
            c.drawPath(p, arrowPaint)
            p.reset()
            p.moveTo(cx - s, cy); p.lineTo(cx - s + t * 1.5f, cy - t); p.lineTo(cx - s + t * 1.5f, cy + t); p.close()
            c.drawPath(p, arrowPaint)
            p.reset()
            p.moveTo(cx + s, cy); p.lineTo(cx + s - t * 1.5f, cy - t); p.lineTo(cx + s - t * 1.5f, cy + t); p.close()
            c.drawPath(p, arrowPaint)
        }

        private fun drawLabel(c: Canvas, label: String, cx: Float, cy: Float, r: Float) {
            textPaint.textSize = when {
                label.length >= 3 -> r * 0.55f
                label.length == 1 && label[0].code > 0x2000 -> r * 0.9f
                else -> r * 0.72f
            }
            val ty = cy - (textPaint.descent() + textPaint.ascent()) / 2f
            c.drawText(label, cx, ty, textPaint)
        }

        private fun drawMouseIcon(c: Canvas, cx: Float, cy: Float, r: Float) {
            val w = r * 0.45f
            val h = r * 0.72f
            val rect = RectF(cx - w, cy - h / 2f, cx + w, cy + h / 2f)
            val corner = w * 0.6f
            c.drawRoundRect(rect, corner, corner, iconStroke)
            val splitY = cy - h / 2f + h * 0.4f
            c.drawLine(cx, cy - h / 2f, cx, splitY, iconStroke)
            c.drawLine(cx - w, splitY, cx + w, splitY, iconStroke)
            val rRect = RectF(cx + dp(1f), cy - h / 2f + dp(1f), cx + w - dp(1f), splitY - dp(1f))
            c.drawRoundRect(rRect, corner * 0.5f, corner * 0.5f, iconFill)
        }

        private fun drawDpadIcon(c: Canvas, cx: Float, cy: Float, r: Float) {
            val s = r * 0.45f
            val t = r * 0.18f
            val p = Path()
            p.moveTo(cx, cy - s); p.lineTo(cx - t, cy - s + t); p.lineTo(cx + t, cy - s + t); p.close()
            c.drawPath(p, iconFill)
            p.reset()
            p.moveTo(cx, cy + s); p.lineTo(cx - t, cy + s - t); p.lineTo(cx + t, cy + s - t); p.close()
            c.drawPath(p, iconFill)
            p.reset()
            p.moveTo(cx - s, cy); p.lineTo(cx - s + t, cy - t); p.lineTo(cx - s + t, cy + t); p.close()
            c.drawPath(p, iconFill)
            p.reset()
            p.moveTo(cx + s, cy); p.lineTo(cx + s - t, cy - t); p.lineTo(cx + s - t, cy + t); p.close()
            c.drawPath(p, iconFill)
            c.drawCircle(cx, cy, t * 0.9f, iconFill)
        }

        private fun findButton(x: Float, y: Float): Btn? {
            val tol = buttonRadius * 1.2f
            return buttons.firstOrNull { btn ->
                val (bx, by) = btnCenter(btn)
                hypot(x - bx, y - by) <= tol
            }
        }

        private fun pressBtn(btn: Btn) {
            when (btn.act) {
                Act.ESC -> pressKey(kEsc)
                Act.ATK -> pressKey(digits[0])
                Act.ENTER -> pressKey(kEnter)
                Act.DCLICK -> pressKey(kRClick)
                else -> {}
            }
        }

        private fun releaseBtn(btn: Btn) {
            when (btn.act) {
                Act.ESC -> releaseKey(kEsc)
                Act.ATK -> releaseKey(digits[0])
                Act.ENTER -> releaseKey(kEnter)
                else -> {}
            }
        }

        private fun triggerBtn(btn: Btn) {
            when (btn.act) {
                Act.GAMEPAD -> openOldGamepad()
                Act.HELP -> showHelp()
                Act.CLOSE -> setRadialActive(false)
                else -> {}
            }
        }

        private fun updateJoy(dx: Float, dy: Float) {
            val keys = directionKeys(dx, dy)
            val oldKeys = joyKeys[joyPointerId] ?: mutableSetOf()
            oldKeys.filter { it !in keys }.forEach { releaseKey(it) }
            keys.filter { it !in oldKeys }.forEach { pressKey(it, haptic = false) }
            if (keys.isEmpty()) joyKeys.remove(joyPointerId)
            else joyKeys[joyPointerId] = keys.toMutableSet()
        }

        private fun releaseJoy() {
            joyKeys.remove(joyPointerId)?.forEach { releaseKey(it) }
        }

        private fun directionKeys(dx: Float, dy: Float): List<Key> {
            if (hypot(dx, dy) < dp(12f)) return emptyList()
            val angle = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble()))
            val sector = (((angle + 22.5 + 360) % 360) / 45).toInt() % 8
            val up = if (modern) kUp else kW
            val down = if (modern) kDown else kS
            val left = if (modern) kLeft else kA
            val right = if (modern) kRight else kD
            return when (sector) {
                0 -> listOf(right)
                1 -> listOf(down, right)
                2 -> listOf(down)
                3 -> listOf(down, left)
                4 -> listOf(left)
                5 -> listOf(up, left)
                6 -> listOf(up)
                7 -> listOf(up, right)
                else -> emptyList()
            }
        }

        fun cancelAll() {
            pointerButtons.values.toList().forEach { releaseBtn(it) }
            pointerButtons.clear()
            if (joyPointerId != -1) {
                releaseJoy()
                joyPointerId = -1
            }
            joyDx = 0f; joyDy = 0f
            invalidate()
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                    val i = e.actionIndex
                    val id = e.getPointerId(i)
                    val x = e.getX(i)
                    val y = e.getY(i)

                    if (joyPointerId == -1 && hypot(x - menuCx, y - menuCy) <= centerRadius) {
                        joyPointerId = id
                        joyDx = x - menuCx
                        joyDy = y - menuCy
                        updateJoy(joyDx, joyDy)
                        invalidate()
                        parent?.requestDisallowInterceptTouchEvent(true)
                        return true
                    }

                    val btn = findButton(x, y)
                    if (btn != null) {
                        pointerButtons[id] = btn
                        pressBtn(btn)
                        invalidate()
                        parent?.requestDisallowInterceptTouchEvent(true)
                        return true
                    }
                    // toque fuera de todo: deja pasar al juego
                    return false
                }
                MotionEvent.ACTION_MOVE -> {
                    var handled = false
                    for (i in 0 until e.pointerCount) {
                        val id = e.getPointerId(i)
                        if (id == joyPointerId) {
                            joyDx = e.getX(i) - menuCx
                            joyDy = e.getY(i) - menuCy
                            updateJoy(joyDx, joyDy)
                            handled = true
                        }
                    }
                    if (handled) { invalidate(); return true }
                    return pointerButtons.isNotEmpty()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                    val i = e.actionIndex
                    val id = e.getPointerId(i)
                    if (id == joyPointerId) {
                        releaseJoy()
                        joyPointerId = -1
                        joyDx = 0f; joyDy = 0f
                        invalidate()
                        return true
                    }
                    val btn = pointerButtons.remove(id)
                    if (btn != null) {
                        releaseBtn(btn)
                        if (btn.act == Act.GAMEPAD || btn.act == Act.HELP || btn.act == Act.CLOSE) {
                            if (findButton(e.getX(i), e.getY(i)) === btn) triggerBtn(btn)
                        }
                        invalidate()
                        return true
                    }
                    return false
                }
                MotionEvent.ACTION_CANCEL -> {
                    cancelAll()
                    return true
                }
            }
            return false
        }
    }

    // ======================================================================
    // Ayuda (en ingles)
    // ======================================================================

    private inner class HelpView : View(context) {
        private val bg = Paint().apply { color = Color.argb(235, 8, 12, 22) }
        private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(255, 150, 200, 255)
            textSize = dp(22f)
            typeface = Typeface.DEFAULT_BOLD
        }
        private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = dp(15f)
        }
        private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(210, 200, 220, 255)
            textSize = dp(13f)
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
        }
        private val linePaint = Paint().apply {
            color = Color.argb(120, 150, 185, 255)
            strokeWidth = dp(1f)
        }

        private val content = """
BUBBLE (white circle)
  Double-tap: open the radial menu.
  Drag: move it anywhere on screen.

CENTER PAD (large circle)
  8-way movement joystick (WASD / Arrows).

ESC
  Press the Escape key.

ATK
  Press the attack key (1).

ENTER (enter symbol)
  Press the Enter key.

DCLICK (mouse icon)
  Right mouse click at the last touched
  position on the game.

GAMEPAD (d-pad icon)
  Open the classic gamepad overlay.

?
  Show this help screen.

X (close)
  Return to the floating bubble.
        """.trimIndent()

        override fun onDraw(c: Canvas) {
            c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bg)
            val m = dp(22f)
            var y = m + titlePaint.textSize
            c.drawText("GAMEPAD HELP", m, y, titlePaint)
            y += dp(10f)
            c.drawLine(m, y, width - m, y, linePaint)
            y += dp(14f) + bodyPaint.textSize

            val lh = bodyPaint.textSize * 1.35f
            for (ln in content.lines()) {
                if (y > height - m - dp(30f)) break
                if (ln.isEmpty()) { y += lh * 0.4f; continue }
                c.drawText(ln, m, y, bodyPaint)
                y += lh
            }
            c.drawText("Tap anywhere to close", width / 2f, height - m, hintPaint)
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (e.actionMasked == MotionEvent.ACTION_UP) hideHelp()
            return true
        }
    }

    // ======================================================================
    // Switch Clasico / Moderno (mando clasico)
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
            c.drawText("Classic", half / 2f, ty, txt)
            c.drawText("Modern", half + half / 2f, ty, txt)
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
    // Boton X del mando clasico (vuelve a la burbuja)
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
    // Panel de botones del mando clasico (multitouch)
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

        private val active = HashMap<Int, Cell>()
        private val slideIds = HashSet<Int>()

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
                    label.length == 1 && label[0].code > 0x2000 -> dp(24f)
                    else -> dp(18f)
                }
                val ty = cell.rect.centerY() - (text.descent() + text.ascent()) / 2f
                c.drawText(label, cell.rect.centerX(), ty, text)
            }
        }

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