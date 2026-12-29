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
import kotlin.math.min
import kotlin.math.sin

@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
class GamepadOverlay(
    context: Context,
    private val webView: WebView,
    // Booster Mode: abrir Ajustes para el permiso "No molestar" PASANDO POR
    // la Activity (marca "awaitingDndPermission" para que el onStop no cierre
    // el juego). Si es null, se abre directo desde BoosterMode.
    private val onOpenDndSettings: (() -> Unit)? = null
) : FrameLayout(context) {

    companion object {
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

        // 10 botones en el menú radial (paso = 360/10 = 36°)
        private const val RADIAL_STEP = 360f / 10f

        private const val PREFS = "gamepad"

        // Doble-tap latch de ALT
        private const val ALT_DOUBLE_TAP_MS = 350L
    }

    // ======================================================================
    // Modelo
    // ======================================================================

    private class Key(
        val label: String,
        val keyCode: Int,
        val scanCode: Int,
        val repeat: Boolean = false,
        val slide: Boolean = false,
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

    private enum class Act { ESC, ATK, ENTER, ALT, TAB, RCLICK, GAMEPAD, HELP, CLOSE, BOOSTER }
    private class Btn(val act: Act, val label: String, val angleDeg: Float)

    private val kEsc = Key("Esc", KeyEvent.KEYCODE_ESCAPE, 1, jsEventKey = "Escape")
    private val kTab = Key("Tab", KeyEvent.KEYCODE_TAB, 15)
    private val kQ = Key("Q", KeyEvent.KEYCODE_Q, 16)
    private val kW = Key("\u2191", KeyEvent.KEYCODE_W, 17, repeat = true, slide = true)
    private val kE = Key("E", KeyEvent.KEYCODE_E, 18)
    private val kA = Key("\u2190", KeyEvent.KEYCODE_A, 30, repeat = true, slide = true)
    private val kS = Key("\u2193", KeyEvent.KEYCODE_S, 31, repeat = true, slide = true)
    private val kD = Key("\u2192", KeyEvent.KEYCODE_D, 32, repeat = true, slide = true)
    private val kEnter = Key("\u21B5", KeyEvent.KEYCODE_ENTER, 28)
    // ALT (v4.5): pedido para el juego. ScanCode 56 = KEY_LEFTALT de Linux,
    // mismo patrón que el resto de las teclas.
    private val kAlt = Key("Alt", KeyEvent.KEYCODE_ALT_LEFT, 56)

    private val kUp = Key("\u2191", KeyEvent.KEYCODE_DPAD_UP, 103, repeat = true, slide = true)
    private val kLeft = Key("\u2190", KeyEvent.KEYCODE_DPAD_LEFT, 105, repeat = true, slide = true)
    private val kDown = Key("\u2193", KeyEvent.KEYCODE_DPAD_DOWN, 108, repeat = true, slide = true)
    private val kRight = Key("\u2192", KeyEvent.KEYCODE_DPAD_RIGHT, 106, repeat = true, slide = true)
    private val kWait = Key("W", KeyEvent.KEYCODE_W, 17)

    private val digits: List<Key> = (1..9).map { n ->
        Key(n.toString(), KeyEvent.KEYCODE_0 + n, n + 1)
    }

    // ======================================================================
    // Inyección de teclas
    // ======================================================================

    private val downTimes = HashMap<Key, Long>()
    private val repeaters = HashMap<Key, Runnable>()

    // ---- Doble-tap para enganchar ALT ----
    // 1er tap: DOWN + UP normal.
    // 2º tap dentro de ALT_DOUBLE_TAP_MS: enviamos DOWN y NO enviamos UP →
    // queda "mantenida" hasta que el jugador vuelva a tocar ALT (1 tap suelta).
    private var altLatched = false
    private var altThisPressIsDoubleTap = false
    private var altLastReleaseTime = 0L

    private fun sendKey(k: Key, action: Int, repeatCount: Int) {
        val now = SystemClock.uptimeMillis()
        val down = downTimes[k] ?: now
        val ev = KeyEvent(
            down, now, action, k.keyCode, repeatCount,
            0, KeyCharacterMap.VIRTUAL_KEYBOARD, k.scanCode, 0,
            InputDevice.SOURCE_KEYBOARD
        )
        webView.dispatchKeyEvent(ev)
    }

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
        if (k === kAlt) { pressAlt(haptic); return }
        if (haptic) performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        if (k.jsEventKey != null) {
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
        if (k === kAlt) { releaseAlt(); return }
        if (k.jsEventKey != null) {
            webView.evaluateJavascript(jsKeyboardEvent("keyup", k.jsEventKey, k.keyCode), null)
            return
        }
        repeaters.remove(k)?.let { removeCallbacks(it) }
        sendKey(k, KeyEvent.ACTION_UP, 0)
        downTimes.remove(k)
    }

    // ---- ALT: doble-tap latch ----

    private fun pressAlt(haptic: Boolean = true) {
        if (haptic) performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        // Ya enganchada: no volver a enviar DOWN (evita duplicado). El
        // siguiente releaseAlt() con altLatched=true la suelta.
        if (altLatched) return
        // Defensivo: si por alguna razón ya está en downTimes, no duplicar.
        if (kAlt in downTimes) return
        val now = SystemClock.uptimeMillis()
        altThisPressIsDoubleTap = (now - altLastReleaseTime) < ALT_DOUBLE_TAP_MS
        webView.requestFocus()
        downTimes[kAlt] = now
        sendKey(kAlt, KeyEvent.ACTION_DOWN, 0)
        refreshAltVisual()
    }

    private fun releaseAlt() {
        // 1) Estaba enganchada → este tap la suelta.
        if (altLatched) {
            altLatched = false
            altThisPressIsDoubleTap = false
            altLastReleaseTime = 0L
            if (kAlt in downTimes) {
                sendKey(kAlt, KeyEvent.ACTION_UP, 0)
                downTimes.remove(kAlt)
            }
            refreshAltVisual()
            return
        }
        // 2) 2º tap seguido → enganchar (NO enviamos UP).
        if (altThisPressIsDoubleTap) {
            altLatched = true
            altThisPressIsDoubleTap = false
            altLastReleaseTime = 0L
            refreshAltVisual()
            return
        }
        // 3) Tap normal: DOWN ya lo mandó pressAlt, ahora el UP.
        if (kAlt in downTimes) {
            sendKey(kAlt, KeyEvent.ACTION_UP, 0)
            downTimes.remove(kAlt)
            altLastReleaseTime = SystemClock.uptimeMillis()
        }
        altThisPressIsDoubleTap = false
        refreshAltVisual()
    }

    /** Fuerza la liberación sin enganchar (para cancelAll / releaseAll / mode switches). */
    private fun forceReleaseAlt() {
        val wasLatched = altLatched
        altLatched = false
        altThisPressIsDoubleTap = false
        altLastReleaseTime = 0L
        if (kAlt in downTimes) {
            sendKey(kAlt, KeyEvent.ACTION_UP, 0)
            downTimes.remove(kAlt)
        }
        if (wasLatched || wasLatched) refreshAltVisual()
    }

    private fun refreshAltVisual() {
        escPad.invalidate()
        radialMenu.invalidate()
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
    private val rightPad = PadView(
        4, 3, allowSlide = false,
        cells = listOf(Cell(kEnter, 0, 0, rowSpan = 3)) +
            digits.mapIndexed { i, k -> Cell(k, 1 + i % 3, i / 3) }
    )
    // ESC + ALT juntos arriba a la izquierda (v4.5)
    private val escPad = PadView(
        2, 1, allowSlide = false,
        cells = listOf(Cell(kEsc, 0, 0), Cell(kAlt, 1, 0))
    )
    private val closeBtn = CloseButton()
    private val modeSwitch = ModeSwitch()
    private val bubble = Bubble()
    private val rightClick = RightClickGesture(webView) { bubble.refreshArmed() }
    private val radialMenu = RadialMenu()
    private val helpView = HelpView()
    private val boosterPanel = BoosterPanel()

    private val controls: List<View> = listOf(leftPad, rightPad, escPad, closeBtn, modeSwitch)

    private var modern = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        .getBoolean("modern", false)

    var isGamepadOn = false
        private set

    private var isRadialOn = false
    private var isHelpOn = false
    private var isBoosterOn = false

    // (v4.5) true mientras el WebView carga una página (modo spinner)
    private var isLoading = false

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
        addView(boosterPanel, full)

        // Toques sobre el juego: RClick armado.
        webView.setOnTouchListener(rightClick)

        controls.forEach { it.visibility = GONE }
        radialMenu.visibility = GONE
        helpView.visibility = GONE
        boosterPanel.visibility = GONE
        applyMode()
        applyMargins()
    }

    // ---- Modo ----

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

    // ---- Insets ----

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

    // ---- Transiciones ----

    fun setGamepadActive(on: Boolean) {
        if (on == isGamepadOn) return
        isGamepadOn = on
        if (on) {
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
            if (!isRadialOn && !isHelpOn && !isBoosterOn) {
                bubble.visibility = VISIBLE
                bubble.wake()
            }
        }
    }

    private fun setRadialActive(on: Boolean) {
        if (on == isRadialOn) return
        isRadialOn = on
        if (on) {
            // Abrir la botonera cancela un RClick pendiente.
            rightClick.armed = false
            if (isGamepadOn) setGamepadActive(false)
            releaseAll()
            bubble.visibility = GONE
            val cx = bubble.x + bubble.width / 2f
            val cy = bubble.y + bubble.height / 2f
            radialMenu.positionAt(cx, cy)
            radialMenu.visibility = VISIBLE
            radialMenu.alpha = 0f
            radialMenu.animate().alpha(1f).setDuration(160).start()
        } else {
            radialMenu.cancelAll()
            radialMenu.animate().alpha(0f).setDuration(120).withEndAction {
                if (!isRadialOn) radialMenu.visibility = GONE
            }.start()
            if (!isGamepadOn && !isHelpOn && !isBoosterOn) {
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

    // ---- Booster Mode (panel ⚡) ----

    private fun openBoosterPanel() {
        if (isBoosterOn) return
        isBoosterOn = true
        boosterPanel.onPanelOpened()
        boosterPanel.visibility = VISIBLE
        boosterPanel.alpha = 0f
        boosterPanel.animate().alpha(1f).setDuration(160).start()
    }

    private fun hideBoosterPanel() {
        if (!isBoosterOn) return
        isBoosterOn = false
        boosterPanel.animate().alpha(0f).setDuration(120).withEndAction {
            if (!isBoosterOn) boosterPanel.visibility = GONE
        }.start()
        if (!isGamepadOn && !isRadialOn && !isHelpOn) {
            bubble.visibility = VISIBLE
            bubble.wake()
        }
    }

    /** Vuelve de Ajustes (permiso DND concedido): refresca panel y menú al instante. */
    fun onBoosterStateChanged() {
        if (isBoosterOn) boosterPanel.refresh()
        radialMenu.invalidate()
    }

    /**
     * (v4.5) Ciclo de carga de página: mientras el WebView carga un enlace,
     * la burbuja (puntero) pasa a modo spinner y cualquier modo abierto
     * —acceso rápido, mando, ayuda o panel ⚡— se cierra solo. Al terminar
     * la carga, la burbuja vuelve a su aspecto normal.
     */
    fun setLoading(loading: Boolean) {
        if (loading == isLoading) return
        isLoading = loading
        if (loading) {
            if (isBoosterOn) hideBoosterPanel()
            if (isHelpOn) hideHelp()
            if (isRadialOn) setRadialActive(false)
            if (isGamepadOn) setGamepadActive(false)
        }
        bubble.setLoading(loading)
    }

    fun releaseAll() {
        // Suelta ALT latcheada primero (idempotente con lo que sigue)
        forceReleaseAlt()
        leftPad.cancelAll()
        rightPad.cancelAll()
        escPad.cancelAll()
        radialMenu.cancelAll()
        downTimes.keys.toList().forEach { releaseKey(it) }
    }

    // ---- Burbuja ----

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
    // Burbuja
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

        // (v4.5) Modo spinner: mientras el WebView carga una página, el punto
        // central de la burbuja se sustituye por un arco giratorio azul.
        private val spinnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(3.5f)
            strokeCap = Paint.Cap.ROUND
            color = Color.argb(255, 95, 150, 255)
        }
        private var loading = false
            private set

        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private var downRawX = 0f
        private var downRawY = 0f
        private var startX = 0f
        private var startY = 0f
        private var moved = false
        private val fade = Runnable {
            // Con RClick armado la burbuja se queda opaca como aviso.
            if (!rightClick.armed) animate().alpha(0.45f).setDuration(300).start()
        }
        private val armedFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(255, 255, 176, 32) }
        private val armedText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textAlign = Paint.Align.CENTER
            textSize = dp(20f)
            typeface = Typeface.DEFAULT_BOLD
        }

        fun refreshArmed() {
            wake()
            invalidate()
        }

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

        /** (v4.5) Puntero ↔ spinner según si la página está cargando. */
        fun setLoading(on: Boolean) {
            if (loading == on) return
            loading = on
            if (on) {
                // Siempre opaco mientras carga (sin el fundido al 45%)
                animate().cancel()
                removeCallbacks(fade)
                alpha = 1f
            } else {
                postDelayed(fade, 2500)
            }
            invalidate()
        }

        override fun onDraw(c: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val r = dp(BUBBLE_RADIUS_DP)
            c.drawCircle(cx, cy + dp(1f), r + dp(3f), halo)
            c.drawCircle(cx, cy, r, fill)
            c.drawCircle(cx, cy, r, ring)
            if (loading) {
                // Arco giratorio (~1 vuelta/segundo, hueco de 110°)
                val t = (SystemClock.uptimeMillis() % 1100L) / 1100f
                val sr = r * 0.48f
                val arc = RectF(cx - sr, cy - sr, cx + sr, cy + sr)
                c.drawArc(arc, t * 360f, 250f, false, spinnerPaint)
                postInvalidateOnAnimation()
            } else {
                if (rightClick.armed) {
                    c.drawCircle(cx, cy, r, armedFill)
                    c.drawText("R", cx, cy - (armedText.descent() + armedText.ascent()) / 2f, armedText)
                } else {
                    c.drawCircle(cx, cy, r * 0.45f, core)
                }
            }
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
    // Menú radial
    // ======================================================================

    private inner class RadialMenu : View(context) {

        private val centerRadius = dp(58f)
        private val buttonRadius = dp(26f)
        private val ringRadius = dp(112f)
        private val totalRadius = ringRadius + buttonRadius

        // 8 botones a 45° desde arriba (sentido horario). El ⚡ (BOOSTER)
        // abre el panel del Booster Mode; iluminado = Modo Prioridad activo;
        // punto ámbar = falta el permiso "No molestar".
        private val buttons = listOf(
            Btn(Act.ESC,     "ESC",    -90f),
            Btn(Act.ATK,     "ATK",    -90f + 1 * RADIAL_STEP),
            Btn(Act.ENTER,   "\u21B5", -90f + 2 * RADIAL_STEP),
            Btn(Act.ALT,     "ALT",    -90f + 3 * RADIAL_STEP),
            Btn(Act.TAB,     "TAB",    -90f + 4 * RADIAL_STEP),
            Btn(Act.RCLICK,  "RClick", -90f + 5 * RADIAL_STEP),
            Btn(Act.GAMEPAD, "",       -90f + 6 * RADIAL_STEP),
            Btn(Act.BOOSTER, "",       -90f + 7 * RADIAL_STEP),
            Btn(Act.HELP,    "?",      -90f + 8 * RADIAL_STEP),
            Btn(Act.CLOSE,   "\u2715", -90f + 9 * RADIAL_STEP)
        )

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(85, 0, 0, 0) }
        private val padFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(160, 40, 70, 140) }
        private val padRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1.5f)
            color = Color.argb(210, 150, 185, 255)
        }
        private val armActive = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(220, 95, 150, 255) }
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
        private val enterStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2.5f)
            color = Color.WHITE
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }
        private val iconFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(200, 220, 235, 255) }
        private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(255, 255, 176, 32) }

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
            drawCenterPad(c, cx, cy)

            val boosterEnabled = BoosterMode.isEnabled(context)
            val boosterActive = boosterEnabled && BoosterMode.isDndActive(context)

            for (btn in buttons) {
                val (bx, by) = btnCenter(btn)
                // ALT latcheada también se muestra como "pressed".
                val latchedAlt = btn.act == Act.ALT && altLatched
                val pressed = pointerButtons.values.any { it === btn } || latchedAlt
                val lit = btn.act == Act.BOOSTER && boosterActive
                c.drawCircle(bx, by, buttonRadius, if (pressed || lit) btnFillOn else btnFill)
                c.drawCircle(bx, by, buttonRadius, btnRing)
                when (btn.act) {
                    Act.ENTER -> drawEnterIcon(c, bx, by, buttonRadius)
                    Act.GAMEPAD -> drawDpadIcon(c, bx, by, buttonRadius)
                    Act.BOOSTER -> {
                        drawBoltIcon(c, bx, by, buttonRadius)
                        // Punto ámbar: el booster quiere silenciar pero falta
                        // el permiso "No molestar" (ver panel ⚡).
                        if (boosterEnabled && !BoosterMode.isDndGranted(context)) {
                            c.drawCircle(
                                bx + buttonRadius * 0.72f,
                                by - buttonRadius * 0.72f,
                                dp(5f), badgePaint
                            )
                        }
                    }
                    else -> drawLabel(c, btn.label, bx, by, buttonRadius)
                }
            }
        }

        // --- D-pad central (cruz sin X) ---

        private fun drawCenterPad(c: Canvas, cx: Float, cy: Float) {
            val R = centerRadius * 0.85f
            val T = R * 0.42f
            val cr = dp(7f)

            val h = Path().apply { addRoundRect(cx - R, cy - T, cx + R, cy + T, cr, cr, Path.Direction.CW) }
            val v = Path().apply { addRoundRect(cx - T, cy - R, cx + T, cy + R, cr, cr, Path.Direction.CW) }
            val cross = Path().apply { op(h, v, Path.Op.UNION) }

            c.drawPath(cross, padFill)
            c.drawPath(cross, padRing)

            val dirs = if (joyPointerId != -1) activeDirections(joyDx, joyDy) else emptySet()
            if ("up" in dirs) {
                val arm = Path().apply { addRoundRect(cx - T, cy - R, cx + T, cy, cr, cr, Path.Direction.CW) }
                c.drawPath(arm, armActive)
            }
            if ("down" in dirs) {
                val arm = Path().apply { addRoundRect(cx - T, cy, cx + T, cy + R, cr, cr, Path.Direction.CW) }
                c.drawPath(arm, armActive)
            }
            if ("left" in dirs) {
                val arm = Path().apply { addRoundRect(cx - R, cy - T, cx, cy + T, cr, cr, Path.Direction.CW) }
                c.drawPath(arm, armActive)
            }
            if ("right" in dirs) {
                val arm = Path().apply { addRoundRect(cx, cy - T, cx + R, cy + T, cr, cr, Path.Direction.CW) }
                c.drawPath(arm, armActive)
            }

            drawArmArrow(c, cx, cy, "up")
            drawArmArrow(c, cx, cy, "down")
            drawArmArrow(c, cx, cy, "left")
            drawArmArrow(c, cx, cy, "right")
        }

        private fun drawArmArrow(c: Canvas, cx: Float, cy: Float, dir: String) {
            val R = centerRadius * 0.85f
            val T = R * 0.42f
            val ah = T * 0.55f
            val al = T * 0.9f
            val inset = dp(3f)

            val p = Path()
            when (dir) {
                "up" -> {
                    p.moveTo(cx, cy - R + inset)
                    p.lineTo(cx - ah, cy - R + inset + al)
                    p.lineTo(cx + ah, cy - R + inset + al)
                }
                "down" -> {
                    p.moveTo(cx, cy + R - inset)
                    p.lineTo(cx - ah, cy + R - inset - al)
                    p.lineTo(cx + ah, cy + R - inset - al)
                }
                "left" -> {
                    p.moveTo(cx - R + inset, cy)
                    p.lineTo(cx - R + inset + al, cy - ah)
                    p.lineTo(cx - R + inset + al, cy + ah)
                }
                "right" -> {
                    p.moveTo(cx + R - inset, cy)
                    p.lineTo(cx + R - inset - al, cy - ah)
                    p.lineTo(cx + R - inset - al, cy + ah)
                }
            }
            p.close()
            c.drawPath(p, arrowPaint)
        }

        // --- Labels / iconos ---

        private fun drawLabel(c: Canvas, label: String, cx: Float, cy: Float, r: Float) {
            textPaint.textSize = when {
                // (v4.5) el "?" de ayuda se agrandó un poco
                label == "?" -> r * 0.85f
                label.length > 3 -> r * 0.42f
                label.length == 3 -> r * 0.55f
                label.length == 1 && label[0].code > 0x2000 -> r * 0.9f
                else -> r * 0.72f
            }
            val ty = cy - (textPaint.descent() + textPaint.ascent()) / 2f
            c.drawText(label, cx, ty, textPaint)
        }

        private fun drawEnterIcon(c: Canvas, cx: Float, cy: Float, r: Float) {
            // (v4.5) s reducido 0.85 -> 0.66: antes sobresalía demasiado
            val s = r * 0.66f
            val body = Path()
            body.moveTo(cx + 0.5f * s, cy - 0.65f * s)
            body.lineTo(cx + 0.5f * s, cy + 0.25f * s)
            body.lineTo(cx - 0.4f * s, cy + 0.25f * s)
            c.drawPath(body, enterStroke)

            val arrow = Path()
            arrow.moveTo(cx - 0.78f * s, cy + 0.25f * s)
            arrow.lineTo(cx - 0.32f * s, cy - 0.08f * s)
            arrow.lineTo(cx - 0.32f * s, cy + 0.58f * s)
            arrow.close()
            c.drawPath(arrow, iconFill)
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

        // Rayo del botón ⚡ (Booster Mode)
        private fun drawBoltIcon(c: Canvas, cx: Float, cy: Float, r: Float) {
            // (v4.5) s reducido 0.85 -> 0.62: era el icono más grande del aro
            val s = r * 0.62f
            val p = Path()
            p.moveTo(cx - 0.10f * s, cy - 1.00f * s)
            p.lineTo(cx - 0.75f * s, cy + 0.18f * s)
            p.lineTo(cx - 0.10f * s, cy + 0.18f * s)
            p.lineTo(cx - 0.28f * s, cy + 1.00f * s)
            p.lineTo(cx + 0.75f * s, cy - 0.18f * s)
            p.lineTo(cx + 0.10f * s, cy - 0.18f * s)
            p.lineTo(cx + 0.28f * s, cy - 1.00f * s)
            p.close()
            c.drawPath(p, iconFill)
        }

        // --- Botones / acciones ---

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
                Act.ALT -> pressKey(kAlt)
                Act.TAB -> pressKey(kTab)
                else -> {}
            }
        }

        private fun releaseBtn(btn: Btn) {
            when (btn.act) {
                Act.ESC -> releaseKey(kEsc)
                Act.ATK -> releaseKey(digits[0])
                Act.ENTER -> releaseKey(kEnter)
                Act.ALT -> releaseKey(kAlt)
                Act.TAB -> releaseKey(kTab)
                else -> {}
            }
        }

        private fun triggerBtn(btn: Btn) {
            when (btn.act) {
                Act.RCLICK -> {
                    setRadialActive(false)
                    rightClick.armed = true
                }
                Act.GAMEPAD -> openOldGamepad()
                Act.HELP -> showHelp()
                Act.CLOSE -> setRadialActive(false)
                Act.BOOSTER -> {
                    // Orden: primero marca el panel abierto (para que el
                    // setRadialActive(false) no re-muestre la burbuja debajo).
                    openBoosterPanel()
                    setRadialActive(false)
                }
                else -> {}
            }
        }

        // --- Joystick de dirección ---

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

        private fun activeDirections(dx: Float, dy: Float): Set<String> {
            if (hypot(dx, dy) < dp(12f)) return emptySet()
            val angle = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble()))
            val sector = (((angle + 22.5 + 360) % 360) / 45).toInt() % 8
            return when (sector) {
                0 -> setOf("right")
                1 -> setOf("down", "right")
                2 -> setOf("down")
                3 -> setOf("down", "left")
                4 -> setOf("left")
                5 -> setOf("up", "left")
                6 -> setOf("up")
                7 -> setOf("up", "right")
                else -> emptySet()
            }
        }

        private fun directionKeys(dx: Float, dy: Float): List<Key> {
            val dirs = activeDirections(dx, dy)
            val up = if (modern) kUp else kW
            val down = if (modern) kDown else kS
            val left = if (modern) kLeft else kA
            val right = if (modern) kRight else kD
            val out = mutableListOf<Key>()
            if ("up" in dirs) out.add(up)
            if ("down" in dirs) out.add(down)
            if ("left" in dirs) out.add(left)
            if ("right" in dirs) out.add(right)
            return out
        }

        fun cancelAll() {
            pointerButtons.values.toList().forEach { releaseBtn(it) }
            pointerButtons.clear()
            if (joyPointerId != -1) {
                releaseJoy()
                joyPointerId = -1
            }
            joyDx = 0f; joyDy = 0f
            // Defensivo: si ALT quedó latcheada (sin dedo encima), soltarla.
            if (altLatched) forceReleaseAlt()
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
                        if (btn.act == Act.GAMEPAD || btn.act == Act.HELP ||
                            btn.act == Act.CLOSE || btn.act == Act.BOOSTER ||
                            btn.act == Act.RCLICK
                        ) {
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
    // Booster Mode — panel de estado (estilo Game Booster de Samsung)
    // ======================================================================

    private inner class BoosterPanel : View(context) {

        private val card = RectF()
        private val powerRect = RectF()
        private val closeRect = RectF()

        private var snap: BoosterMode.Snapshot = BoosterMode.snapshot(context)
        private var lastSample = 0L

        private val backdrop = Paint().apply { color = Color.argb(150, 0, 0, 0) }
        private val cardBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(242, 14, 20, 36) }
        private val cardRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1.5f)
            color = Color.argb(200, 150, 185, 255)
        }
        private val dividerPaint = Paint().apply {
            color = Color.argb(120, 150, 185, 255)
            strokeWidth = dp(1f)
        }
        private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(255, 150, 200, 255)
            textSize = dp(16f)
            typeface = Typeface.DEFAULT_BOLD
        }
        private val modeNamePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = dp(14f)
            typeface = Typeface.DEFAULT_BOLD
        }
        private val descPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(220, 200, 220, 255)
            textSize = dp(10.5f)
        }
        private val statePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = dp(12f)
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.RIGHT
        }
        private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(210, 200, 220, 255)
            textSize = dp(12f)
        }
        private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = dp(12f)
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.RIGHT
        }
        private val valueWarn = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(255, 255, 176, 32)
            textSize = dp(12f)
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.RIGHT
        }
        private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(190, 170, 195, 230)
            textSize = dp(10f)
            textAlign = Paint.Align.CENTER
        }
        private val powerOn = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(255, 64, 140, 255) }
        private val powerOff = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(230, 70, 85, 115) }
        private val powerGlow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2.5f)
            color = Color.argb(180, 120, 180, 255)
        }
        private val powerIcon = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(3f)
            strokeCap = Paint.Cap.ROUND
            color = Color.WHITE
        }
        private val closeStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2f)
            strokeCap = Paint.Cap.ROUND
            color = Color.argb(230, 200, 220, 255)
        }
        private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(255, 255, 176, 32) }

        private var downX = 0f
        private var downY = 0f

        fun onPanelOpened() {
            refresh()
        }

        fun refresh() {
            snap = BoosterMode.snapshot(context)
            lastSample = SystemClock.elapsedRealtime()
            invalidate()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            val cw = min(w * 0.92f, dp(320f))
            val ch = min(h * 0.94f, dp(196f))
            card.set(
                w / 2f - cw / 2f, h / 2f - ch / 2f,
                w / 2f + cw / 2f, h / 2f + ch / 2f
            )
            // Botón power (círculo izquierdo de la fila de modo)
            val pcx = card.left + dp(40f)
            val pcy = card.top + dp(68f)
            val pr = dp(26f)
            powerRect.set(pcx - pr, pcy - pr, pcx + pr, pcy + pr)
            // X (cerrar)
            closeRect.set(card.right - dp(38f), card.top + dp(6f), card.right - dp(6f), card.top + dp(38f))
        }

        override fun onDraw(c: Canvas) {
            // Refresco de datos ~1/s mientras el panel está visible
            if (SystemClock.elapsedRealtime() - lastSample > 1000L) refresh()
            if (visibility == VISIBLE) postInvalidateDelayed(1000L)

            c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), backdrop)

            val cd = dp(10f)
            c.drawRoundRect(card, cd, cd, cardBg)
            c.drawRoundRect(card, cd, cd, cardRing)

            // Título + X
            c.drawText("BOOSTER MODE", card.left + dp(14f), card.top + dp(24f), titlePaint)
            c.drawLine(
                closeRect.centerX() - dp(5f), closeRect.centerY() - dp(5f),
                closeRect.centerX() + dp(5f), closeRect.centerY() + dp(5f), closeStroke
            )
            c.drawLine(
                closeRect.centerX() - dp(5f), closeRect.centerY() + dp(5f),
                closeRect.centerX() + dp(5f), closeRect.centerY() - dp(5f), closeStroke
            )
            c.drawLine(card.left + dp(14f), card.top + dp(34f), card.right - dp(14f), card.top + dp(34f), dividerPaint)

            // ---- Fila del modo: power button + textos + estado ----
            val pcx = powerRect.centerX()
            val pcy = powerRect.centerY()
            val pr = (powerRect.width()) / 2f

            val active = snap.enabled && snap.dndActive
            c.drawCircle(pcx, pcy, pr * 0.78f, if (active) powerOn else powerOff)
            if (active) c.drawCircle(pcx, pcy, pr * 0.95f, powerGlow)
            drawPowerSymbol(c, pcx, pcy, pr * 0.40f)
            if (snap.enabled && !snap.dndGranted) {
                c.drawCircle(pcx + pr * 0.68f, pcy - pr * 0.68f, dp(5f), badgePaint)
            }

            c.drawText("Modo Prioridad", card.left + dp(76f), card.top + dp(60f), modeNamePaint)

            val (stateText, stateColor) = when {
                !snap.enabled -> "DESACTIVADO" to Color.argb(255, 150, 160, 180)
                !snap.dndGranted -> "SIN PERMISO" to Color.argb(255, 255, 176, 32)
                snap.dndActive -> "ACTIVADO" to Color.argb(255, 110, 205, 120)
                else -> "DESACTIVADO" to Color.argb(255, 150, 160, 180)
            }
            statePaint.color = stateColor
            c.drawText(stateText, card.right - dp(14f), card.top + dp(60f), statePaint)

            c.drawText("Silencia llamadas y notificaciones", card.left + dp(76f), card.top + dp(76f), descPaint)
            c.drawText("(excepto alarmas) mientras juegas", card.left + dp(76f), card.top + dp(89f), descPaint)

            c.drawLine(card.left + dp(14f), card.top + dp(100f), card.right - dp(14f), card.top + dp(100f), dividerPaint)

            // ---- Filas de estado ----
            val rows: List<Pair<String, String>> = listOf(
                "Temperatura" to tempValue(),
                "Batería" to batteryValue(),
                "Memoria" to ramValue(),
                "Game Mode" to (snap.gameMode ?: "\u2014")
            )
            var y = card.top + dp(118f)
            for ((label, value) in rows) {
                c.drawText(label, card.left + dp(14f), y, labelPaint)
                val vPaint = if (label == "Batería" && snap.powerSave) valueWarn else valuePaint
                c.drawText(value, card.right - dp(14f), y, vPaint)
                y += dp(18f)
            }

            val hint = if (snap.enabled && !snap.dndGranted) {
                "Toca \u23FB para conceder el permiso \u201CNo molestar\u201D"
            } else {
                "Toca \u23FB para activar/desactivar \u00B7 toca fuera para cerrar"
            }
            c.drawText(hint, card.centerX(), card.bottom - dp(11f), hintPaint)
        }

        private fun drawPowerSymbol(c: Canvas, cx: Float, cy: Float, r: Float) {
            val arc = RectF(cx - r, cy - r, cx + r, cy + r)
            // Arco con hueco de 60° arriba (símbolo de power clásico)
            c.drawArc(arc, 300f, 300f, false, powerIcon)
            c.drawLine(cx, cy - r - dp(2f), cx, cy - r * 0.15f, powerIcon)
        }

        private fun tempValue(): String {
            if (snap.battTempC < 0f) return "\u2014"
            val label = when {
                snap.battTempC < 38f -> "Buena"
                snap.battTempC < 42f -> "Aceptable"
                else -> "Alta"
            }
            return "$label \u00B7 %.1f \u00B0C".format(snap.battTempC)
        }

        private fun batteryValue(): String {
            val pct = if (snap.battPct >= 0) "${snap.battPct}%" else "\u2014"
            return if (snap.powerSave) {
                "$pct \u00B7 Ahorro activo"
            } else if (snap.charging) {
                "$pct \u00B7 Cargando"
            } else {
                pct
            }
        }

        private fun ramValue(): String {
            if (snap.ramFreeMB <= 0) return "\u2014"
            val gb = snap.ramFreeMB / 1024f
            val free = if (gb >= 1f) {
                "%.1f GB".format(gb)
            } else {
                "${snap.ramFreeMB} MB"
            }
            val label = when {
                snap.ramFreePct >= 35 -> "Buena"
                snap.ramFreePct >= 20 -> "Justa"
                else -> "Baja"
            }
            return "$label \u00B7 $free libres"
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    downX = e.x
                    downY = e.y
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    val tap = hypot(e.x - downX, e.y - downY) < dp(14f)
                    if (tap) {
                        when {
                            closeRect.contains(e.x, e.y) -> hideBoosterPanel()
                            powerRect.contains(e.x, e.y) -> onPowerTap()
                            !card.contains(e.x, e.y) -> hideBoosterPanel()
                        }
                    } else if (!card.contains(e.x, e.y)) {
                        hideBoosterPanel()
                    }
                    return true
                }
            }
            return true
        }

        private fun onPowerTap() {
            if (BoosterMode.isDndGranted(context)) {
                // Toggle normal: ON/OFF del booster completo
                BoosterMode.setActive(context, !BoosterMode.isEnabled(context))
            } else {
                // Encendido sin permiso: guardar la preferencia y llevar a
                // Ajustes (por la Activity, para no cerrar el juego al salir).
                BoosterMode.setActive(context, true)
                val opener = onOpenDndSettings
                if (opener != null) opener() else BoosterMode.openDndSettings(context)
            }
            refresh()
        }
    }

    // ======================================================================
    // Ayuda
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
  Spinner: a page is loading (open
  modes close automatically).

CENTER D-PAD (cross)
  8-way movement joystick (WASD / Arrows).

ESC
  Press the Escape key.

ALT
  Tap: press Alt.
  Double-tap: keep it held (latched).
  Tap again: release it.

ATK
  Press the attack key (1).

ENTER (enter symbol)
  Press the Enter key.

TAB
  Press the Tab key.

RCLICK
  Closes the menu; the next tap on
  the game is a right click.

GAMEPAD (d-pad icon)
  Open the classic gamepad overlay.
  ESC and ALT sit at the top-left.

BOOSTER (bolt icon)
  Open Booster Mode: priority mode
  (silence calls and notifications,
  except alarms), game mode and
  device status.

? (question mark)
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
    // ModeSwitch / CloseButton / PadView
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
                // ALT latcheada se dibuja como "pressed" aunque no haya dedo.
                val on = cell in pressed || (cell.key === kAlt && altLatched)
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

        private fun drop(id: Int, force: Boolean = false) {
            active.remove(id)?.let { cell ->
                if (force && cell.key === kAlt) {
                    forceReleaseAlt()
                } else {
                    releaseKey(cell.key)
                }
                invalidate()
            }
        }

        fun cancelAll() {
            active.keys.toList().forEach { drop(it, force = true) }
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