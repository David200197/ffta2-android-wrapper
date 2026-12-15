package com.ffta2.wrapper

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.InputMethodManager
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import java.util.Locale

/**
 * NATIVE KEYBOARD (v4.9.2) - replaces the Android keyboard inside the game.
 *
 * DESIGN: transparent overlay (no dark scrim, no keyboard bar background).
 * What you type is shown as plain text (no input box) centered in the free
 * area above the keyboard:
 *
 *   ┌──────────────────────────────────────────┐
 *   │                                           │
 *   │                                           │
 *   │              FIELD TITLE                  │  <- plain text, centered in
 *   │              Magic hero▊                  │     the free area above
 *   │                3/24                       │     the keyboard
 *   │                                           │
 *   │   q  w  e  r  t  y  u  i  o  p           │
 *   │     a  s  d  f  g  h  j  k  l  ñ         │  <- QWERTY keyboard,
 *   │   ⇧  z  x  c  v  b  n  m      ⌫          │     3 layers
 *   │  ?123   ,   SPACE   .   CLOSE  SEND       │     (abc / ?123 / =\<)
 *   │   Hold a vowel for accents · …            │
 *   └──────────────────────────────────────────┘
 *
 * How it works (3 pieces):
 *
 *  1) JS BRIDGE ([BRIDGE_JS]): a mini-script (separate from patch.js, NOT
 *     touched) injected at document-start ONLY on ffta2.dev. It listens to
 *     focusin / focusout / click on <input>/<textarea> and notifies Kotlin
 *     via addJavascriptInterface. It also exposes window.__nkSet (writes to
 *     the field with the native setter + 'input' event, the standard trick
 *     for React inputs), window.__nkEnter(dirty) (FULL Enter: keydown ->
 *     change -> form submit -> keyup) and window.__nkCommit(dirty)
 *     (change on close, without blur: the game never sees a spurious blur).
 *
 *  2) IME BLOCKING (KeyboardSupport.kt): on game pages,
 *     KeyboardWebView.onCreateInputConnection() returns null and
 *     onCheckIsTextEditor() returns false -> Android NEVER opens its own
 *     keyboard. Since some Chromium/IME versions force it anyway,
 *     MainActivity also has a "watchdog": if IME insets appear on the game,
 *     it is closed instantly (see onKeyboardInsets).
 *
 *  3) THIS LAYER: full-screen overlay on top of the game (invisible click
 *     catcher + centered text + keyboard at the bottom). It does not steal
 *     focus from the WebView: focus stays on the game field and everything
 *     typed is sent to it through JS.
 *
 * UX: haptic + color on press, SHIFT by tap and lock by double tap (with an
 * underline: short = next, wide = locked), ?123 symbol layer and a second
 * =\< layer, accents by LONG PRESS on vowels and c/n (blue dot in the corner
 * of keys that have accents), BACKSPACE with auto-delete while held, n/max
 * counter, placeholder, masked passwords, number/tel fields open directly on
 * ?123, and the blue "SEND" key (single-line fields: sends Enter + change +
 * form submit and closes; multiline: return key that inserts a line break).
 * The CLOSE key closes the keyboard and CLEARS the text; tapping outside the
 * keyboard or the Back gesture closes it keeping what was typed.
 * If the game removes focus (focusout), the layer closes by itself.
 */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
class NativeKeyboard(context: Context, private val webView: WebView) : FrameLayout(context) {

    companion object {
        private const val TAG = "NativeKeyboard"

        /** Name of the object exposed to the page (window.NativeKeyboardBridge). */
        private const val JS_NAME = "NativeKeyboardBridge"

        /** Same origins as patch.js: the bridge only lives in the game. */
        private val ORIGIN_RULES = setOf("https://ffta2.dev", "https://*.ffta2.dev")

        private const val OPEN_MS = 210L
        private const val CLOSE_MS = 150L

        /** How much the layer darkens the game (0..1). 0 = transparent, 0.55 = original. */
        private const val SCRIM_ALPHA = 0.85f

        /**
         * JS bridge (document-start, ffta2.dev). Mind the Kotlin format:
         * it is a raw string, the JS cannot use the dollar sign.
         *
         * Decisions already taken on the JS side (so Kotlin doesn't repeat them):
         *  - autofocus on page load (without a user tap) -> does NOT open
         *    the keyboard, like Chrome does.
         *  - hidden inputs -> ignored, EXCEPT if focus comes from a real tap
         *    (hidden capturers of the emulator).
         *  - when the user closes it, window.__nkClosedAt is set: if the page
         *    re-focuses the field programmatically right after (chats that
         *    "recapture" focus after sending), it is ignored to avoid bouncing.
         *  - click on an ALREADY focused field reopens the keyboard (focusin
         *    does not repeat if the field never lost focus).
         *  - supports shadow DOM (composedPath + deepActive) and iframes.
         *  - info() sends the field title (placeholder / aria-label / name)
         *    and the type (number/tel -> ?123 layer).
         */
        private const val BRIDGE_JS = """(function(){
 if(window.__nkBridge)return;window.__nkBridge=true;
 var B=window.NativeKeyboardBridge;if(!B)return;
 var TYPABLE={text:1,search:1,password:1,email:1,url:1,tel:1,nickname:1,number:1,textarea:1};
 var touched=false,lastTouch=0;
 document.addEventListener('touchstart',function(){touched=true;lastTouch=Date.now()},true);
 document.addEventListener('mousedown',function(){touched=true;lastTouch=Date.now()},true);
 function ok(el){
  try{
   if(!el||!el.tagName||el.disabled||el.readOnly)return false;
   if(el.isContentEditable===true)return true;
   var tg=el.tagName;
   if(tg!=='INPUT'&&tg!=='TEXTAREA')return false;
   var t=tg==='TEXTAREA'?'textarea':(el.getAttribute('type')||'text').toLowerCase();
   return !!TYPABLE[t];
  }catch(x){return false}
 }
 function label(el){
  try{
   var l=el.getAttribute('placeholder')||el.getAttribute('aria-label')||el.getAttribute('name')||'';
   if(!l&&el.tagName==='TEXTAREA')l='Text';
   if(!l)l='Type here';
   return l.length>48?l.slice(0,48)+'\u2026':l;
  }catch(x){return 'Type here'}
 }
 function info(el){
  var t=el.tagName==='TEXTAREA'?'textarea':(el.getAttribute('type')||'text');
  var r=el.getBoundingClientRect();
  return JSON.stringify({
   host:location.host,
   value:(el.isContentEditable===true)?(el.textContent||''):String(el.value==null?'':el.value),
   label:label(el),
   type:t.toLowerCase(),
   multiline:el.tagName==='TEXTAREA',
   password:t==='password',
   maxLength:el.maxLength>0?el.maxLength:-1,
   placeholder:el.getAttribute('placeholder')||'',
   visible:r.width>0&&r.height>0
  });
 }
 function realTarget(e){
  try{if(e.composedPath&&e.composedPath().length)return e.composedPath()[0]}catch(x){}
  return e.target;
 }
 function deepActive(){
  var el=document.activeElement,hops=0;
  while(el&&el.shadowRoot&&el.shadowRoot.activeElement&&hops<5){el=el.shadowRoot.activeElement;hops++}
  if(el&&el.tagName==='IFRAME'){try{var d=el.contentDocument;if(d&&d.activeElement)el=d.activeElement}catch(x){}}
  return el;
 }
 document.addEventListener('focusin',function(e){
  var el=realTarget(e);if(!ok(el))return;
  var now=Date.now(),closed=window.__nkClosedAt||0;
  if(closed&&now-closed<900&&lastTouch<=closed)return;
  window.__nkClosedAt=0;
  if(!touched)return;
  var r=el.getBoundingClientRect();
  var tap=now-lastTouch<800;
  if(!tap&&(r.width<=0||r.height<=0))return;
  try{B.onFocus(info(el))}catch(x){}
 },true);
 document.addEventListener('click',function(e){
  if(window.__nkOpen)return;
  var el=realTarget(e);if(!ok(el))return;
  if(el!==deepActive())return;
  try{B.onFocus(info(el))}catch(x){}
 },true);
 document.addEventListener('focusout',function(){
  setTimeout(function(){
   var a=deepActive();
   if(a&&a!==document.body&&a!==document.documentElement&&ok(a))return;
   try{B.onBlur()}catch(x){}
  },130)
 },true);
 window.__nkSet=function(v){
  var el=deepActive();if(!el||!el.tagName)return;
  try{
   if(el.isContentEditable===true){el.textContent=v;el.dispatchEvent(new Event('input',{bubbles:true}));return}
   var proto=(el.tagName==='TEXTAREA')?HTMLTextAreaElement.prototype:HTMLInputElement.prototype;
   var d=Object.getOwnPropertyDescriptor(proto,'value');
   if(d&&d.set)d.set.call(el,v);else el.value=v;
   el.dispatchEvent(new Event('input',{bubbles:true}));
  }catch(x){}
 };
 window.__nkEnter=function(dirty){
  var el=deepActive();if(!el||!el.tagName)return;
  try{
   var ev=new KeyboardEvent('keydown',{bubbles:true,cancelable:true,composed:true,key:'Enter',code:'Enter'});
   try{
    Object.defineProperty(ev,'keyCode',{get:function(){return 13}});
    Object.defineProperty(ev,'which',{get:function(){return 13}})
   }catch(x){}
   el.dispatchEvent(ev);
   if(dirty){try{el.dispatchEvent(new Event('change',{bubbles:true}))}catch(x){}}
   if(!ev.defaultPrevented){
    var form=null;
    try{form=el.closest?el.closest('form'):null}catch(x){}
    if(form){
     var sent=false;
     try{form.requestSubmit();sent=true}catch(x){}
     if(!sent){try{form.dispatchEvent(new Event('submit',{bubbles:true,cancelable:true}))}catch(x){}}
    }
   }
   var up=new KeyboardEvent('keyup',{bubbles:true,composed:true,key:'Enter',code:'Enter'});
   try{
    Object.defineProperty(up,'keyCode',{get:function(){return 13}});
    Object.defineProperty(up,'which',{get:function(){return 13}})
   }catch(x){}
   el.dispatchEvent(up);
  }catch(x){}
 };
 window.__nkCommit=function(dirty){
  var el=deepActive();if(!el||!el.tagName)return;
  if(dirty){try{el.dispatchEvent(new Event('change',{bubbles:true}))}catch(x){}}
 };
 var a0=deepActive();
 if(a0&&ok(a0)&&touched){try{B.onFocus(info(a0))}catch(x){}}
 try{B.onReady(location.host)}catch(x){}
})();"""
    }

    // ======================================================================
    // State
    // ======================================================================

    /** Data of the field focused in the game. */
    class FieldInfo(
        val value: String = "",
        val label: String = "Type here",
        val placeholder: String = "",
        val multiline: Boolean = false,
        val password: Boolean = false,
        val numeric: Boolean = false,
        val maxLength: Int = -1,
        val visible: Boolean = true
    ) {
        companion object { val EMPTY = FieldInfo() }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var field = FieldInfo.EMPTY
    private val buffer = StringBuilder()

    /** true while the layer is open (or opening). */
    var isShowing = false
        private set

    /** The value changed since it was opened (for 'change' on close/send). */
    private var dirtySinceOpen = false

    /** Moment of the last open (to ignore blurs caused by field switches). */
    private var lastOpenAtMs = 0L

    /** Bottom/side insets (navigation bar / cutout) for the keyboard. */
    private var insetBottom = 0
    private var insetLeft = 0
    private var insetRight = 0

    /** NOTE: declare BEFORE [keys] (initialization order matters). */
    private val keyListener = object : KeyboardView.Listener {
        override fun onInsert(text: String) {
            val max = field.maxLength
            if (max in 1..9999 && buffer.length + text.length > max) return
            buffer.append(text)
            dirtySinceOpen = true
            pushValue()
            stage.setText(buffer.toString())
        }

        override fun onBackspace() {
            if (buffer.isEmpty()) return
            buffer.setLength(buffer.length - 1)
            dirtySinceOpen = true
            pushValue()
            stage.setText(buffer.toString())
        }

        override fun onClose() {
            // CLOSE key: clears the text (also in the game field) and closes.
            buffer.setLength(0)
            dirtySinceOpen = true
            pushValue()
            stage.setText("")
            dismiss(commitField = true)
        }

        override fun onEnter() {
            if (field.multiline) {
                onInsert("\n")
            } else {
                // "SEND" key: full Enter = keydown -> change -> form submit
                // -> keyup, and the layer closes.
                val dirtyArg = if (dirtySinceOpen) "true" else "false"
                js("window.__nkEnter&&window.__nkEnter(" + dirtyArg + ")")
                dirtySinceOpen = false
                dismiss(commitField = false, viaEnter = true)
            }
        }
    }

    // ======================================================================
    // Views
    // ======================================================================

    private val scrim: View = View(context).apply {
        setBackgroundColor(Color.argb(255, 3, 7, 16))   // night-blue veil (alpha 0 = invisible)
        alpha = 0f
        // Tapping outside the keyboard closes it (like a dialog).
        // setOnClickListener marks the view as clickable.
        setOnClickListener { dismiss(commitField = true) }
    }

    /** Plain centered text + title + counter (above the keyboard). */
    private val stage = StageView(context)

    /** 3-layer Spanish QWERTY keyboard (BOTTOM of the screen). */
    private val keys = KeyboardView(context, keyListener)

    init {
        clipChildren = false
        clipToPadding = false
        visibility = GONE

        addView(scrim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // CENTER: the text (does not intercept touches: they fall to the scrim and close)
        addView(stage, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // BOTTOM: the keyboard
        addView(
            keys,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.BOTTOM
            }
        )
    }

    /** Tells the text how much space the keyboard takes so it centers above it. */
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        val kh = if (keys.height > 0) keys.height else boardHeightPx()
        stage.setReserve((kh + insetBottom).toFloat())
    }

    // ======================================================================
    // Public API (used by MainActivity)
    // ======================================================================

    /**
     * Registers the JS interface and the bridge's document-start script.
     * CALL BEFORE loadUrl()/restoreState() (same as the patch).
     */
    fun install() {
        try {
            webView.addJavascriptInterface(Bridge(), JS_NAME)
        } catch (e: Throwable) {
            Log.e(TAG, "addJavascriptInterface failed", e)
        }
        var docStart = false
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            try {
                WebViewCompat.addDocumentStartJavaScript(webView, BRIDGE_JS, ORIGIN_RULES)
                docStart = true
            } catch (e: Throwable) {
                Log.e(TAG, "addDocumentStartJavaScript failed (lateInject will cover it)", e)
            }
        }
        Log.i(TAG, "bridge installed (document-start=$docStart)")
    }

    /**
     * When a game page finishes loading, if the bridge is missing
     * (old WebView without document-start), inject it late. Same safety net
     * as LAYER 3 of PatchWebViewClient.
     */
    fun lateInject(url: String?) {
        if (!PatchWebViewClient.isGameUrl(url)) return
        js("if(!window.__nkBridge){" + BRIDGE_JS + "}")
    }

    /**
     * A page starts loading: close the keyboard and decide whether on that
     * page the Android IME stays blocked (game) or allowed (other pages,
     * e.g. the Discord OAuth login).
     */
    fun onPageStarted(url: String?) {
        if (isShowing) dismiss(commitField = false)
        if (url != null) (webView as? KeyboardWebView)?.blockIme = PatchWebViewClient.isGameUrl(url)
    }

    /** Opens the keyboard with an unknown field (fallback without JS bridge). */
    fun onImeFallback() {
        if (isShowing) return
        // In case the bridge has not been injected yet (document-start not
        // supported and the page still loading): inject it right now so
        // __nkSet/__nkEnter work from the first tap.
        js("if(!window.__nkBridge){" + BRIDGE_JS + "}")
        open(FieldInfo.EMPTY)
    }

    // (isShowing is the property above: true if the layer is open; Back closes it before navigating)

    /**
     * Closes the layer.
     *
     *  [commitField] = true when requested by the user (outside tap,
     *  Back gesture): the close is marked (anti-bounce), 'change' fires if
     *  the value changed and the field KEEPS focus (the game sees no
     *  spurious blur; the next tap on the field reopens the keyboard).
     *
     *  [viaEnter] = true on "SEND": Enter already fired the change (and the
     *  form submit) from the bridge; here we only mark the close.
     *
     *  Both false: the page lost focus on its own (focusout) or started
     *  navigating; nothing is sent to the field.
     */
    fun dismiss(commitField: Boolean, viaEnter: Boolean = false) {
        if (!isShowing) return
        isShowing = false
        keys.cancelTouch()
        when {
            viaEnter -> js("window.__nkClosedAt=Date.now();window.__nkOpen=0")
            commitField -> {
                val dirtyArg = if (dirtySinceOpen) "true" else "false"
                js("window.__nkClosedAt=Date.now();window.__nkOpen=0;" +
                    "window.__nkCommit&&window.__nkCommit(" + dirtyArg + ")")
                dirtySinceOpen = false
            }
            else -> js("window.__nkOpen=0")
        }
        scrim.animate().alpha(0f).setDuration(CLOSE_MS).start()
        stage.animate()
            .alpha(0f)
            .translationY(-dpI(10).toFloat())
            .setDuration(CLOSE_MS)
            .setInterpolator(AccelerateInterpolator())
            .start()
        keys.animate()
            .translationY(boardHeightPx().toFloat())
            .setDuration(CLOSE_MS)
            .setInterpolator(AccelerateInterpolator())
            .withEndAction {
                if (!isShowing) {
                    visibility = GONE
                    keys.translationY = 0f
                    stage.alpha = 1f
                    stage.translationY = 0f
                    scrim.alpha = 0f
                }
            }
            .start()
    }

    // ======================================================================
    // Internal flow
    // ======================================================================
    private fun open(f: FieldInfo) {
        if (!f.visible) return
        field = f
        buffer.setLength(0)
        buffer.append(f.value)
        dirtySinceOpen = false
        stage.bind(f, buffer.toString())
        keys.setEnterMode(f.multiline)
        keys.resetTransient()
        if (f.numeric) keys.setStartLayer(symbols = true)  // number/tel -> ?123
        lastOpenAtMs = SystemClock.uptimeMillis()
        js("window.__nkOpen=1")
        // In case the system IME slipped in: out it goes (the MainActivity
        // watchdog also catches it, this avoids it "on the way").
        hideSystemIme()
        if (!isShowing) {
            isShowing = true
            visibility = VISIBLE
            scrim.alpha = 0f
            scrim.animate().alpha(SCRIM_ALPHA).setDuration(OPEN_MS - 40).start()
            stage.alpha = 0f
            stage.translationY = -dpI(14).toFloat()
            stage.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(OPEN_MS)
                .setInterpolator(DecelerateInterpolator())
                .start()
            keys.translationY = boardHeightPx().toFloat()
            keys.animate()
                .translationY(0f)
                .setDuration(OPEN_MS)
                .setInterpolator(DecelerateInterpolator())
                .start()
        }
    }

    /** The focused field changed (focusin). The JSON comes from the bridge. */
    private fun openFromJson(json: String) {
        try {
            val o = JSONObject(json)
            if (!o.optBoolean("visible", true)) return
            val type = o.optString("type", "text")
            open(
                FieldInfo(
                    value = o.optString("value", ""),
                    label = o.optString("label", "Type here").ifEmpty { "Type here" },
                    placeholder = o.optString("placeholder", ""),
                    multiline = o.optBoolean("multiline", false),
                    password = o.optBoolean("password", false),
                    numeric = type.equals("number", true) || type.equals("tel", true),
                    maxLength = o.optInt("maxLength", -1),
                    visible = true
                )
            )
        } catch (e: Throwable) {
            Log.w(TAG, "invalid onFocus JSON", e)
        }
    }

    /** The game removed focus from the field (confirmed focusout). */
    private fun onFieldBlurred() {
        if (!isShowing) return
        // Field switch A->B: B's focusin reopens just before; A's delayed
        // focusout arrives <280ms later -> ignore it.
        if (SystemClock.uptimeMillis() - lastOpenAtMs < 280) return
        dismiss(commitField = false)
    }

    /** The bridge is alive on this page -> the Android IME stays blocked. */
    private fun onBridgeReady(host: String) {
        (webView as? KeyboardWebView)?.blockIme = PatchWebViewClient.isGameHost(host)
    }

    /** Writes the buffer value into the game field (React inputs included). */
    private fun pushValue() {
        val q = JSONObject.quote(buffer.toString())
        js("window.__nkSet&&window.__nkSet(" + q + ")")
    }

    /** Protected evaluateJavascript (the WebView may already be destroyed). */
    private fun js(code: String) {
        try {
            webView.evaluateJavascript(code, null)
        } catch (_: Throwable) {
        }
    }

    /** Best effort to close the system IME (does nothing if already closed). */
    private fun hideSystemIme() {
        try {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE)
                as? InputMethodManager ?: return
            imm.hideSoftInputFromWindow(webView.windowToken, 0)
        } catch (_: Throwable) {
        }
    }

    /** Keyboard height measured by hand (to animate before the first layout). */
    private fun boardHeightPx(): Int {
        return try {
            val wspec = MeasureSpec.makeMeasureSpec(maxOf(width, 1), MeasureSpec.EXACTLY)
            val hspec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            keys.measure(wspec, hspec)
            if (keys.measuredHeight > 0) keys.measuredHeight else dpI(210)
        } catch (_: Throwable) {
            dpI(210)
        }
    }

    private fun dpI(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    // ======================================================================
    // Insets: the keyboard respects cutout / navigation bar
    // ======================================================================

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bars = insets.getInsets(WindowInsets.Type.navigationBars())
            val cut = insets.getInsets(WindowInsets.Type.displayCutout())
            insetBottom = maxOf(bars.bottom, cut.bottom)
            insetLeft = maxOf(bars.left, cut.left)
            insetRight = maxOf(bars.right, cut.right)
        } else {
            @Suppress("DEPRECATION")
            val cutB = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                insets.displayCutout?.safeInsetBottom ?: 0
            } else 0
            @Suppress("DEPRECATION")
            val cutL = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                insets.displayCutout?.safeInsetLeft ?: 0
            } else 0
            @Suppress("DEPRECATION")
            val cutR = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                insets.displayCutout?.safeInsetRight ?: 0
            } else 0
            @Suppress("DEPRECATION")
            insetBottom = maxOf(insets.systemWindowInsetBottom, cutB)
            @Suppress("DEPRECATION")
            insetLeft = maxOf(insets.systemWindowInsetLeft, cutL)
            @Suppress("DEPRECATION")
            insetRight = maxOf(insets.systemWindowInsetRight, cutR)
        }
        // The keyboard (bottom) and the text respect the sides; only the
        // keyboard respects the bottom inset. The scrim covers EVERYTHING.
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child === scrim) continue
            val lp = child.layoutParams as? FrameLayout.LayoutParams ?: continue
            if (lp.gravity == Gravity.BOTTOM) {
                lp.bottomMargin = insetBottom
            }
            lp.leftMargin = insetLeft
            lp.rightMargin = insetRight
            child.requestLayout()
        }
        // Do not consume: the gamepad and the rest of the hierarchy keep theirs.
        return insets
    }

    // ======================================================================
    // JS bridge <- page (WebView thread: ALWAYS repost to the main one)
    // ======================================================================

    private inner class Bridge {
        @JavascriptInterface
        fun onReady(host: String) {
            mainHandler.post { onBridgeReady(host) }
        }

        @JavascriptInterface
        fun onFocus(json: String) {
            mainHandler.post { openFromJson(json) }
        }

        @JavascriptInterface
        fun onBlur() {
            mainHandler.post { onFieldBlurred() }
        }
    }

    // ======================================================================
    // Plain centered text ("typing mode") - title + text + counter
    // ======================================================================

    /**
     * No box: the field title (small, top), the text you have typed (large,
     * blinking blue caret) or the placeholder, and below it the n/max
     * counter. Everything is centered horizontally and vertically in the
     * free area above the keyboard, with a soft shadow so it stays readable
     * over any game scene. Passwords are drawn as dots. If the text does not
     * fit, the END is shown (where you type) with a leading "…".
     */
    private class StageView(context: Context) : View(context) {

        var field = FieldInfo.EMPTY
            private set
        private var text = ""
        private var reserveBottom = 0f

        private val d = resources.displayMetrics.density
        private val shadowColor = Color.argb(200, 0, 0, 0)

        private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(230, 143, 178, 255)   // #8FB2FF
            textSize = 12f * d
            letterSpacing = 0.12f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
            setShadowLayer(4f * d, 0f, 1f * d, shadowColor)
        }
        private val counterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(255, 143, 170, 220)
            textSize = 12f * d
            textAlign = Paint.Align.CENTER
            setShadowLayer(4f * d, 0f, 1f * d, shadowColor)
        }
        private val counterFull = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(255, 226, 162, 75)    // limit reached
            textSize = 12f * d
            textAlign = Paint.Align.CENTER
            setShadowLayer(4f * d, 0f, 1f * d, shadowColor)
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(255, 234, 241, 255)   // #EAF1FF
            textSize = 26f * d
            textAlign = Paint.Align.LEFT
            setShadowLayer(6f * d, 0f, 2f * d, shadowColor)
        }
        private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(200, 160, 180, 220)
            textSize = 22f * d
            textAlign = Paint.Align.LEFT
            setShadowLayer(6f * d, 0f, 2f * d, shadowColor)
        }
        private val caretPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(255, 95, 150, 255)    // #5F96FF
        }
        private val caretRect = RectF()

        fun bind(f: FieldInfo, t: String) {
            field = f
            text = t
            invalidate()
        }

        fun setText(t: String) {
            text = t
            invalidate()
        }

        /** Pixels at the bottom taken by the keyboard (text centers above them). */
        fun setReserve(px: Float) {
            if (px != reserveBottom) {
                reserveBottom = px
                invalidate()
            }
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val areaH = (height - reserveBottom).coerceAtLeast(0f)
            val padX = 24f * d
            val availW = w - 2f * padX

            // --- text to show ---
            val full = if (field.password) "•".repeat(text.length) else text.replace('\n', '↵')
            val hasText = full.isNotEmpty()
            val shown = fitTail(full, textPaint, availW)
            val tw = if (hasText) textPaint.measureText(shown) else 0f

            // --- vertical position: only the text line, centered in the free area ---
            val textH = 36f * d
            val top = ((areaH - textH) / 2f).coerceAtLeast(0f)

            // text line
            val cy = top + textH / 2f
            var caretX: Float
            if (hasText) {
                val startX = (w - tw) / 2f
                val ty = cy - (textPaint.descent() + textPaint.ascent()) / 2f
                canvas.drawText(shown, 0, shown.length, startX, ty, textPaint)
                caretX = startX + tw + 3f * d
            } else if (field.placeholder.isNotEmpty()) {
                val ph = ellipsize(field.placeholder, hintPaint, availW)
                val phW = hintPaint.measureText(ph)
                val startX = (w - phW) / 2f
                val ty = cy - (hintPaint.descent() + hintPaint.ascent()) / 2f
                canvas.drawText(ph, 0, ph.length, startX, ty, hintPaint)
                caretX = startX - 6f * d
            } else {
                caretX = w / 2f
            }

            // blue caret (530ms blink)
            if ((SystemClock.uptimeMillis() / 530L) % 2L == 0L) {
                caretX = caretX.coerceAtMost(w - padX)
                val caretH = 30f * d
                val caretCy = cy + 5f * d   // lowered a bit
                caretRect.set(caretX, caretCy - caretH / 2f, caretX + 2.5f * d, caretCy + caretH / 2f)
                canvas.drawRoundRect(caretRect, 1.2f * d, 1.2f * d, caretPaint)
            }

            // Only repaint while visible (caret blink).
            if (isShown) postInvalidateOnAnimation()
        }

        private fun dp(v: Int): Float = v * d

        /** If the text is wider than [maxW], keep the END (where you type) with a leading "…". */
        private fun fitTail(s: String, p: Paint, maxW: Float): String {
            if (s.isEmpty() || p.measureText(s) <= maxW) return s
            var start = 1
            while (start < s.length - 1 && p.measureText("…" + s.substring(start)) > maxW) start++
            return "…" + s.substring(start)
        }

        /** Trims the text with "…" if it measures more than [maxW] px. */
        private fun ellipsize(s: String, p: Paint, maxW: Float): String {
            if (maxW <= 0f || p.measureText(s) <= maxW) return s
            var end = s.length
            while (end > 1 && p.measureText(s.substring(0, end) + "…") > maxW) end--
            return s.substring(0, end) + "…"
        }
    }

    // ======================================================================
    // Keyboard (Canvas) - VKB design from patch.js v4.9, transparent background
    // ======================================================================

    /**
     * Spanish QWERTY keyboard with ENE on the main row and THREE layers:
     * letters (abc), symbols (?123) and extra symbols (=\<). Bottom row:
     * layer switch / comma / SPACE / period / CLOSE / "SEND" (or return in multiline
     * fields).
     *
     * Touch: press -> highlights; release over the key -> types. Sliding
     * between keys corrects aim. Long press on a vowel (or c/n) opens the
     * accent popup with the base option centered over the key (like GBoard);
     * keys with accents carry a blue dot in the top right. Holding BACKSPACE
     * deletes in a loop. SHIFT: 1 tap = next letter uppercase, double tap =
     * locked (short / wide underline).
     */
    private class KeyboardView(context: Context, private val listener: Listener) : View(context) {

        interface Listener {
            fun onInsert(text: String)
            fun onBackspace()
            fun onEnter()
            fun onClose()
        }

        private enum class Kind { LETTER, CHAR, SHIFT, BACKSPACE, SYMBOLS, SPACE, CLOSE, ENTER }

        private class KKey(
            val kind: Kind,
            val base: String,
            val weight: Float = 1f,
            val accents: String = ""
        )

        // --- layers (same shape per row: 10 / 10 / 9 / 5) --------------------
        private val layerAbc = listOf(
            listOf(
                KKey(Kind.LETTER, "q"), KKey(Kind.LETTER, "w"),
                KKey(Kind.LETTER, "e", accents = "éèëê"),
                KKey(Kind.LETTER, "r"), KKey(Kind.LETTER, "t"),
                KKey(Kind.LETTER, "y"),
                KKey(Kind.LETTER, "u", accents = "úùüû"),
                KKey(Kind.LETTER, "i", accents = "íìïî"),
                KKey(Kind.LETTER, "o", accents = "óòöôõº"),
                KKey(Kind.LETTER, "p")
            ),
            listOf(
                KKey(Kind.LETTER, "a", accents = "áàäâãª"), KKey(Kind.LETTER, "s"),
                KKey(Kind.LETTER, "d"), KKey(Kind.LETTER, "f"),
                KKey(Kind.LETTER, "g"), KKey(Kind.LETTER, "h"),
                KKey(Kind.LETTER, "j"), KKey(Kind.LETTER, "k"),
                KKey(Kind.LETTER, "l"), KKey(Kind.LETTER, "ñ")
            ),
            listOf(
                KKey(Kind.SHIFT, "", 1.55f), KKey(Kind.LETTER, "z"),
                KKey(Kind.LETTER, "x"), KKey(Kind.LETTER, "c", accents = "ç"),
                KKey(Kind.LETTER, "v"), KKey(Kind.LETTER, "b"),
                KKey(Kind.LETTER, "n", accents = "ñ"), KKey(Kind.LETTER, "m"),
                KKey(Kind.BACKSPACE, "", 1.55f)
            ),
            listOf(
                KKey(Kind.SYMBOLS, "", 1.55f), KKey(Kind.CHAR, ","),
                KKey(Kind.SPACE, "", 3.4f), KKey(Kind.CHAR, "."),
                KKey(Kind.CLOSE, "", 1.9f), KKey(Kind.ENTER, "", 2.0f)
            )
        )

        private val layerSym = listOf(
            listOf(
                KKey(Kind.CHAR, "1"), KKey(Kind.CHAR, "2"), KKey(Kind.CHAR, "3"),
                KKey(Kind.CHAR, "4"), KKey(Kind.CHAR, "5"), KKey(Kind.CHAR, "6"),
                KKey(Kind.CHAR, "7"), KKey(Kind.CHAR, "8"), KKey(Kind.CHAR, "9"),
                KKey(Kind.CHAR, "0")
            ),
            listOf(
                KKey(Kind.CHAR, "@"), KKey(Kind.CHAR, "#"), KKey(Kind.CHAR, "$"),
                KKey(Kind.CHAR, "%"), KKey(Kind.CHAR, "&"), KKey(Kind.CHAR, "*"),
                KKey(Kind.CHAR, "-"), KKey(Kind.CHAR, "+"), KKey(Kind.CHAR, "("),
                KKey(Kind.CHAR, ")")
            ),
            listOf(
                KKey(Kind.CHAR, "="), KKey(Kind.CHAR, "/"), KKey(Kind.CHAR, "\\"),
                KKey(Kind.CHAR, ":"), KKey(Kind.CHAR, ";"), KKey(Kind.CHAR, "\""),
                KKey(Kind.CHAR, "'"), KKey(Kind.CHAR, "!"), KKey(Kind.CHAR, "¡"),
                KKey(Kind.CHAR, "¿")
            ),
            listOf(
                KKey(Kind.SYMBOLS, "", 1.55f), KKey(Kind.CHAR, ","),
                KKey(Kind.SPACE, "", 3.4f), KKey(Kind.CHAR, "."),
                KKey(Kind.CLOSE, "", 1.9f), KKey(Kind.ENTER, "", 2.0f)
            )
        )

        private val layerSym2 = listOf(
            listOf(
                KKey(Kind.CHAR, "~"), KKey(Kind.CHAR, "`"), KKey(Kind.CHAR, "|"),
                KKey(Kind.CHAR, "•"), KKey(Kind.CHAR, "√"), KKey(Kind.CHAR, "π"),
                KKey(Kind.CHAR, "÷"), KKey(Kind.CHAR, "×"), KKey(Kind.CHAR, "¶"),
                KKey(Kind.CHAR, "§")
            ),
            listOf(
                KKey(Kind.CHAR, "€"), KKey(Kind.CHAR, "£"), KKey(Kind.CHAR, "¥"),
                KKey(Kind.CHAR, "¢"), KKey(Kind.CHAR, "^"), KKey(Kind.CHAR, "°"),
                KKey(Kind.CHAR, "«"), KKey(Kind.CHAR, "»"), KKey(Kind.CHAR, "—"),
                KKey(Kind.CHAR, "·")
            ),
            listOf(
                KKey(Kind.CHAR, "["), KKey(Kind.CHAR, "]"), KKey(Kind.CHAR, "{"),
                KKey(Kind.CHAR, "}"), KKey(Kind.CHAR, "<"), KKey(Kind.CHAR, ">"),
                KKey(Kind.CHAR, "…"), KKey(Kind.CHAR, "_"), KKey(Kind.CHAR, "®"),
                KKey(Kind.CHAR, "™")
            ),
            listOf(
                KKey(Kind.SYMBOLS, "", 1.55f), KKey(Kind.CHAR, ","),
                KKey(Kind.SPACE, "", 3.4f), KKey(Kind.CHAR, "."),
                KKey(Kind.CLOSE, "", 1.9f), KKey(Kind.ENTER, "", 2.0f)
            )
        )

        /** abc -> ?123 -> =\< -> abc (like the VKB design). */
        private val layers = listOf(layerAbc, layerSym, layerSym2)

        private var pageIndex = 0
        private val page: List<List<KKey>>
            get() = layers[pageIndex]

        private var shiftOn = false
        private var capsLock = false
        private var multilineEnter = false
        private var lastShiftTap = 0L

        // --- key layout ---
        private var grid: Array<Array<RectF>> = emptyArray()
        private var keyH = 0f
        private var gap = 0f
        private var sidePad = 0f
        private var padTop = 0f
        private var padBottom = 0f
        private var hintH = 0f

        // --- touch state ---
        private var pr = -1
        private var pc = -1
        private var activePtr = -1
        private var popupOn = false
        private var popupSel = -1
        private var popupR = -1
        private var popupC = -1
        private var popupChars: List<String> = emptyList()
        private val popupRect = RectF()
        private var popupChipW = 0f
        private var popupChipGap = 0f
        private var popupPad = 0f
        private var repeated = false

        companion object {
            // VKB design timings (VKB_HOLD_MS / VKB_REPEAT_DELAY / MS)
            private const val LONG_PRESS_MS = 350L
            private const val REPEAT_DELAY_MS = 380L
            private const val REPEAT_EVERY_MS = 70L
            private const val DOUBLE_TAP_MS = 300L

            // Night-blue palette (the one from patch.js v4.9 virtual keyboard).
            // NOTE: no `const` because Color.argb() is a function call, not a
            // compile-time constant. Initialized once when the class loads.
            private val COL_BOARD_BG   = Color.argb(247, 10, 15, 29)   // #0A0F1D ~.97 (unused: transparent)
            private val COL_BOARD_EDGE = Color.argb(255, 34, 50, 90)   // #22325A (unused: transparent)
            private val COL_KEY_BG     = Color.argb(215, 26, 36, 64)   // #1A2440, slightly translucent
            private val COL_KEY_EDGE   = Color.argb(255, 46, 63, 110)  // #2E3F6E
            private val COL_BLUE       = Color.argb(255, 95, 150, 255) // #5F96FF
            private val COL_BLUE_LIGHT = Color.argb(255, 143, 192, 255)// #8FC0FF
            private val COL_TEXT       = Color.argb(255, 223, 232, 255)// #DFE8FF
            private val COL_TEXT_ON    = Color.argb(255, 4, 16, 42)    // #04102A
            private val COL_SPACE      = Color.argb(255, 157, 184, 232)// #9DB8E8
            private val COL_HINT       = Color.argb(255, 143, 170, 220) // brighter: readable without a background
            private val COL_ACC_DOT    = Color.argb(191, 143, 178, 255) // #8FB2FF @.75
            private val COL_POPUP_BG   = Color.argb(255, 16, 26, 48)    // #101A30
            private val COL_POPUP_EDGE = Color.argb(255, 44, 58, 99)    // #2C3A63

            private const val HINT_TEXT =
                "Hold a vowel for accents · SHIFT ×2 = lock · Hold BACKSPACE = auto-delete"
        }

        // Paints (colors are set when drawing each key/state)
        private val keyFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val keyEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1f
        }
        private val keyText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COL_TEXT
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
        }
        private val smallText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COL_TEXT
            textAlign = Paint.Align.CENTER
        }
        private val mutedText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COL_SPACE
            textAlign = Paint.Align.CENTER
            letterSpacing = 0.2f
        }
        private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COL_HINT
            textSize = 12f
            textAlign = Paint.Align.CENTER
            setShadowLayer(4f, 0f, 1f, Color.argb(200, 0, 0, 0))
        }
        private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = COL_ACC_DOT }

        private val iconPath = Path()
        private val tmpRect = RectF()

        private val repeatRun = object : Runnable {
            override fun run() {
                repeated = true
                listener.onBackspace()
                postDelayed(this, REPEAT_EVERY_MS)
            }
        }
        private val popupRun = Runnable { openPopupIfAny() }

        // ------------------------------------------------------------------
        // Internal API
        // ------------------------------------------------------------------

        fun setEnterMode(multiline: Boolean) {
            if (multilineEnter != multiline) {
                multilineEnter = multiline
                invalidate()
            }
        }

        /** number/tel fields: open directly on the symbols layer (?123). */
        fun setStartLayer(symbols: Boolean) {
            pageIndex = if (symbols) 1 else 0
            invalidate()
        }

        /** Field switch: back to letters + lowercase (no animation). */
        fun resetTransient() {
            pageIndex = 0
            shiftOn = false
            capsLock = false
            cancelTouch()
        }

        /** Releases everything (on layer close, system CANCEL, etc.). */
        fun cancelTouch() {
            cancelTimers()
            repeated = false
            pr = -1
            pc = -1
            activePtr = -1
            popupOn = false
            popupSel = -1
            popupChars = emptyList()
            popupR = -1
            popupC = -1
            invalidate()
        }

        /** Layer key label: ?123 / =\< / abc. */
        private fun cycleLabel(): String = when (pageIndex) {
            0 -> "?123"
            1 -> "=\\<"
            else -> "abc"
        }

        // ------------------------------------------------------------------
        // Measure and layout
        // ------------------------------------------------------------------

        private fun metrics() {
            val dm = resources.displayMetrics
            val screenHdp = dm.heightPixels / dm.density
            val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            // Keys proportional to the screen (9.3vh of the VKB design),
            // with caps so they don't get too small on small screens.
            keyH = (if (landscape) (screenHdp * 0.093f).coerceIn(30f, 46f) else 52f) * dm.density
            gap = (if (landscape) (screenHdp * 0.0085f).coerceIn(2.5f, 5f) else 6f) * dm.density
            sidePad = 8f * dm.density
            padTop = 7f * dm.density
            padBottom = 8f * dm.density
            hintH = keyH * 0.50f
            keyEdge.strokeWidth = maxOf(1f, 0.9f * dm.density)
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            metrics()
            val h = (padTop + 4f * keyH + 3f * gap + hintH + padBottom + 0.5f).toInt()
            setMeasuredDimension(
                View.getDefaultSize(suggestedMinimumWidth, widthMeasureSpec),
                View.resolveSize(h, heightMeasureSpec)
            )
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            layoutKeys(w.toFloat())
        }

        private fun layoutKeys(w: Float) {
            // The 3 layers share the same row/weight shape: the grid is
            // computed once over the abc layer.
            grid = Array(layerAbc.size) { r ->
                val row = layerAbc[r]
                val n = row.size
                var totalW = 0f
                for (k in row) totalW += k.weight
                val avail = w - 2f * sidePad - (n - 1) * gap
                var x = sidePad
                Array(n) { c ->
                    val kw = row[c].weight / totalW * avail
                    val top = padTop + r * (keyH + gap)
                    val rect = RectF(x, top, x + kw, top + keyH)
                    x += kw + gap
                    rect
                }
            }
        }

        // ------------------------------------------------------------------
        // Touch
        // ------------------------------------------------------------------

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    activePtr = event.getPointerId(0)
                    val hit = hitKey(event.getX(0), event.getY(0))
                    pr = hit?.first ?: -1
                    pc = hit?.second ?: -1
                    repeated = false
                    if (pr >= 0) {
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        armTimersFor(page[pr][pc])
                    }
                    invalidate()
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    val i = event.findPointerIndex(activePtr)
                    if (i < 0) return true
                    val x = event.getX(i)
                    val y = event.getY(i)
                    if (popupOn) {
                        popupSel = popupHit(x, y)
                        invalidate()
                        return true
                    }
                    val hit = hitKey(x, y)
                    if (hit == null) {
                        if (pr != -1) {
                            pr = -1
                            pc = -1
                            cancelTimers()
                            invalidate()
                        }
                    } else if (hit.first != pr || hit.second != pc) {
                        // sliding between keys corrects aim
                        pr = hit.first
                        pc = hit.second
                        repeated = false
                        cancelTimers()
                        armTimersFor(page[pr][pc])
                        invalidate()
                    }
                    return true
                }

                MotionEvent.ACTION_UP -> {
                    cancelTimers()
                    val i = event.findPointerIndex(activePtr)
                    if (i < 0) {
                        clearPress()
                        return true
                    }
                    val x = event.getX(i)
                    val y = event.getY(i)
                    if (popupOn) {
                        if (popupSel >= 0) {
                            listener.onInsert(popupChars[popupSel])
                        } else {
                            // released without choosing an accent: over the base key -> base letter
                            val hit = hitKey(x, y)
                            if (hit != null && hit.first == popupR && hit.second == popupC) {
                                listener.onInsert(popupChars[0])
                            }
                        }
                        if (shiftOn && !capsLock) shiftOn = false
                        popupOn = false
                        popupSel = -1
                        popupChars = emptyList()
                        popupR = -1
                        popupC = -1
                        pr = -1
                        pc = -1
                        invalidate()
                        return true
                    }
                    val hit = hitKey(x, y)
                    if (pr >= 0 && hit != null && hit.first == pr && hit.second == pc && !repeated) {
                        activate(page[pr][pc])
                    }
                    clearPress()
                    return true
                }

                MotionEvent.ACTION_CANCEL -> {
                    cancelTouch()
                    return true
                }
            }
            return false
        }

        private fun clearPress() {
            pr = -1
            pc = -1
            activePtr = -1
            invalidate()
        }

        private fun armTimersFor(k: KKey) {
            if (k.kind == Kind.BACKSPACE) {
                postDelayed(repeatRun, REPEAT_DELAY_MS)
            } else if (k.kind == Kind.LETTER && k.accents.isNotEmpty()) {
                postDelayed(popupRun, LONG_PRESS_MS)
            }
        }

        private fun cancelTimers() {
            removeCallbacks(repeatRun)
            removeCallbacks(popupRun)
        }

        private fun activate(k: KKey) {
            when (k.kind) {
                Kind.LETTER -> {
                    listener.onInsert(shifted(k.base))
                    if (shiftOn && !capsLock) shiftOn = false
                }
                Kind.CHAR -> listener.onInsert(k.base)
                Kind.SPACE -> listener.onInsert(" ")
                Kind.BACKSPACE -> listener.onBackspace()
                Kind.ENTER -> listener.onEnter()
                Kind.CLOSE -> listener.onClose()
                Kind.SYMBOLS -> {
                    pageIndex = (pageIndex + 1) % layers.size
                    shiftOn = false
                }
                Kind.SHIFT -> toggleShift()
            }
        }

        private fun toggleShift() {
            val now = SystemClock.uptimeMillis()
            if (capsLock) {
                capsLock = false
                shiftOn = false
            } else if (shiftOn && now - lastShiftTap < DOUBLE_TAP_MS) {
                capsLock = true
            } else {
                shiftOn = !shiftOn
            }
            lastShiftTap = now
        }

        private fun shifted(base: String): String =
            if (shiftOn || capsLock) base.uppercase(Locale.ROOT) else base

        private fun openPopupIfAny() {
            if (pr < 0) return
            val key = page[pr][pc]
            if (key.kind != Kind.LETTER || key.accents.isEmpty()) return
            val upper = shiftOn || capsLock
            val chars = ArrayList<String>(1 + key.accents.length)
            chars.add(if (upper) key.base.uppercase(Locale.ROOT) else key.base)
            for (ch in key.accents) chars.add(if (upper) ch.uppercase(Locale.ROOT) else ch.toString())
            popupChars = chars
            popupR = pr
            popupC = pc
            popupOn = true
            popupSel = -1

            val anchor = grid[popupR][popupC]
            val n = chars.size
            popupChipW = keyH * 0.75f
            popupChipGap = 2f * resources.displayMetrics.density
            popupPad = 3f * resources.displayMetrics.density
            val h = 2f * popupPad + popupChipW
            val w = 2f * popupPad + n * popupChipW + (n - 1) * popupChipGap
            // The BASE option is centered over the pressed key (like
            // GBoard); the popup extends to the right.
            var left = anchor.centerX() - popupPad - popupChipW / 2f
            val maxX = width - sidePad - w
            left = left.coerceIn(sidePad, maxOf(sidePad, maxX))
            // Above the key (over the game, like the VKB design; the
            // parent does not clip children).
            val top = anchor.top - h - 5f * resources.displayMetrics.density
            popupRect.set(left, top, left + w, top + h)
            invalidate()
        }

        private fun popupHit(x: Float, y: Float): Int {
            if (!popupRect.contains(x, y)) return -1
            val n = popupChars.size
            val idx = ((x - popupRect.left - popupPad + popupChipGap / 2f) /
                (popupChipW + popupChipGap)).toInt()
            return idx.coerceIn(0, n - 1)
        }

        private fun hitKey(x: Float, y: Float): Pair<Int, Int>? {
            for (r in grid.indices) {
                val row = grid[r]
                if (row.isEmpty()) continue
                if (y < row[0].top || y > row[0].bottom) continue
                for (c in row.indices) {
                    if (row[c].contains(x, y)) return r to c
                }
            }
            return null
        }

        // ------------------------------------------------------------------
        // Drawing
        // ------------------------------------------------------------------

        override fun onDraw(canvas: Canvas) {
            // Transparent background: only the keys are drawn.
            val p = page
            for (r in grid.indices) {
                for (c in grid[r].indices) {
                    drawKey(canvas, p[r][c], grid[r][c], r == pr && c == pc && !popupOn)
                }
            }

            // Hint line (only on the abc layer; the space is always reserved
            // so the keyboard doesn't jump when switching layers).
            hintPaint.textSize = maxOf(9f * resources.displayMetrics.density, keyH * 0.235f)
            val cy = padTop + 4f * keyH + 3f * gap + hintH / 2f
            if (pageIndex == 0) {
                drawCentered(canvas, HINT_TEXT, width / 2f, cy, hintPaint)
            }

            if (popupOn) drawPopup(canvas)
        }

        private fun drawKey(canvas: Canvas, k: KKey, rect: RectF, pressed: Boolean) {
            val rad = keyH * 0.14f

            val specialOn = (k.kind == Kind.SHIFT && (shiftOn || capsLock)) ||
                (k.kind == Kind.SYMBOLS && pageIndex != 0)
            val blue = specialOn || k.kind == Kind.ENTER

            val fillC: Int
            val edgeC: Int
            val txtC: Int
            when {
                pressed && blue -> { fillC = COL_BLUE_LIGHT; edgeC = COL_BLUE_LIGHT; txtC = COL_TEXT_ON }
                pressed -> { fillC = COL_BLUE; edgeC = COL_BLUE_LIGHT; txtC = Color.WHITE }
                blue -> { fillC = COL_BLUE; edgeC = COL_BLUE_LIGHT; txtC = COL_TEXT_ON }
                else -> { fillC = COL_KEY_BG; edgeC = COL_KEY_EDGE; txtC = COL_TEXT }
            }

            keyFill.color = fillC
            canvas.drawRoundRect(rect, rad, rad, keyFill)
            // Key border (VKB design): 1px inside
            keyEdge.color = edgeC
            tmpRect.set(rect)
            tmpRect.inset(keyEdge.strokeWidth / 2f, keyEdge.strokeWidth / 2f)
            canvas.drawRoundRect(tmpRect, rad, rad, keyEdge)

            val cx = rect.centerX()
            val cy = rect.centerY()
            when (k.kind) {
                Kind.LETTER, Kind.CHAR -> {
                    keyText.textSize = keyH * 0.40f
                    keyText.color = txtC
                    drawCentered(canvas, if (k.kind == Kind.LETTER) shifted(k.base) else k.base, cx, cy, keyText)
                    // Blue dot in the top right: accents available by
                    // long press (letters layer only).
                    if (k.kind == Kind.LETTER && k.accents.isNotEmpty() && pageIndex == 0) {
                        canvas.drawCircle(
                            rect.right - keyH * 0.17f, rect.top + keyH * 0.17f,
                            keyH * 0.048f, dotPaint
                        )
                    }
                }
                Kind.SPACE -> {
                    mutedText.textSize = keyH * 0.23f
                    mutedText.color = if (pressed) Color.WHITE else COL_SPACE
                    drawCentered(canvas, "SPACE", cx, cy, mutedText)
                }
                Kind.SYMBOLS -> {
                    smallText.textSize = keyH * 0.32f
                    smallText.color = txtC
                    drawCentered(canvas, cycleLabel(), cx, cy, smallText)
                }
                Kind.CLOSE -> {
                    smallText.textSize = keyH * 0.27f
                    smallText.color = txtC
                    smallText.typeface = Typeface.DEFAULT_BOLD
                    drawCentered(canvas, "CLOSE", cx, cy, smallText)
                    smallText.typeface = Typeface.DEFAULT
                }
                Kind.ENTER -> {
                    if (multilineEnter) {
                        drawEnterIcon(canvas, cx, cy, keyH * 0.46f, txtC)
                    } else {
                        smallText.textSize = keyH * 0.30f
                        smallText.color = txtC
                        smallText.typeface = Typeface.DEFAULT_BOLD
                        drawCentered(canvas, "SEND", cx, cy, smallText)
                        smallText.typeface = Typeface.DEFAULT
                    }
                }
                Kind.SHIFT -> drawShiftIcon(canvas, cx, cy, keyH * 0.42f, capsLock, txtC)
                Kind.BACKSPACE -> drawBackspaceIcon(canvas, cx, cy, keyH * 0.46f, txtC)
            }
        }

        private fun drawCentered(canvas: Canvas, text: String, cx: Float, cy: Float, p: Paint) {
            val y = cy - (p.descent() + p.ascent()) / 2f
            canvas.drawText(text, cx, y, p)
        }

        /** Filled SHIFT arrow + underline (short = next, wide = locked). */
        private fun drawShiftIcon(canvas: Canvas, cx: Float, cy: Float, s: Float,
                                  lock: Boolean, txtC: Int) {
            iconPaint.color = txtC
            iconPaint.style = Paint.Style.FILL
            iconPath.reset()
            iconPath.moveTo(cx, cy - s / 2f)
            iconPath.lineTo(cx + s * 0.42f, cy + s * 0.06f)
            iconPath.lineTo(cx + s * 0.18f, cy + s * 0.06f)
            iconPath.lineTo(cx + s * 0.18f, cy + s * 0.40f)
            iconPath.lineTo(cx - s * 0.18f, cy + s * 0.40f)
            iconPath.lineTo(cx - s * 0.18f, cy + s * 0.06f)
            iconPath.lineTo(cx - s * 0.42f, cy + s * 0.06f)
            iconPath.close()
            canvas.drawPath(iconPath, iconPaint)
            iconPaint.style = Paint.Style.STROKE

            // VKB underline: short and semi-transparent when SHIFT is off;
            // wide and opaque when SHIFT is locked.
            iconPaint.strokeWidth = maxOf(2f, s * 0.09f)
            iconPaint.alpha = if (lock) 255 else 140
            val lw = if (lock) s * 1.30f else s * 0.72f
            val ly = cy + s * 0.78f
            canvas.drawRoundRect(
                cx - lw / 2f, ly - s * 0.035f, cx + lw / 2f, ly + s * 0.035f,
                s * 0.035f, s * 0.035f, iconPaint
            )
            iconPaint.alpha = 255
        }

        private fun drawBackspaceIcon(canvas: Canvas, cx: Float, cy: Float, s: Float, txtC: Int) {
            iconPaint.color = txtC
            iconPaint.strokeWidth = maxOf(2f, s * 0.09f)
            tmpRect.set(cx - s / 2f, cy - s * 0.30f, cx + s / 2f, cy + s * 0.30f)
            canvas.drawRoundRect(tmpRect, s * 0.12f, s * 0.12f, iconPaint)
            val w = s * 0.16f
            canvas.drawLine(cx - w, cy - w, cx + w, cy + w, iconPaint)
            canvas.drawLine(cx - w, cy + w, cx + w, cy - w, iconPaint)
        }

        /** Return (multiline fields): L-shaped arrow with a tip (VKB icon). */
        private fun drawEnterIcon(canvas: Canvas, cx: Float, cy: Float, s: Float, txtC: Int) {
            iconPaint.color = txtC
            iconPaint.strokeWidth = maxOf(2f, s * 0.10f)
            iconPath.reset()
            iconPath.moveTo(cx - s / 2f, cy - s * 0.16f)
            iconPath.lineTo(cx + s * 0.32f, cy - s * 0.16f)
            iconPath.lineTo(cx + s * 0.32f, cy + s * 0.28f)
            canvas.drawPath(iconPath, iconPaint)
            iconPath.reset()
            iconPath.moveTo(cx + s * 0.14f, cy + s * 0.12f)
            iconPath.lineTo(cx + s * 0.32f, cy + s * 0.30f)
            iconPath.lineTo(cx + s * 0.50f, cy + s * 0.12f)
            canvas.drawPath(iconPath, iconPaint)
        }

        /** Accent popup: separate chips (VKB design), base over the key. */
        private fun drawPopup(canvas: Canvas) {
            val rad = keyH * 0.12f
            keyFill.color = COL_POPUP_BG
            canvas.drawRoundRect(popupRect, rad, rad, keyFill)
            keyEdge.color = COL_POPUP_EDGE
            tmpRect.set(popupRect)
            tmpRect.inset(keyEdge.strokeWidth / 2f, keyEdge.strokeWidth / 2f)
            canvas.drawRoundRect(tmpRect, rad, rad, keyEdge)

            val n = popupChars.size
            val chipH = popupRect.height() - 2f * popupPad
            for (i in 0 until n) {
                val cell = RectF(
                    popupRect.left + popupPad + i * (popupChipW + popupChipGap),
                    popupRect.top + popupPad,
                    popupRect.left + popupPad + i * (popupChipW + popupChipGap) + popupChipW,
                    popupRect.top + popupPad + chipH
                )
                val sel = i == popupSel
                keyFill.color = if (sel) COL_BLUE else COL_KEY_BG
                canvas.drawRoundRect(cell, keyH * 0.10f, keyH * 0.10f, keyFill)
                keyEdge.color = if (sel) COL_BLUE_LIGHT else COL_KEY_EDGE
                tmpRect.set(cell)
                tmpRect.inset(keyEdge.strokeWidth / 2f, keyEdge.strokeWidth / 2f)
                canvas.drawRoundRect(tmpRect, keyH * 0.10f, keyH * 0.10f, keyEdge)
                keyText.textSize = keyH * 0.34f
                keyText.color = if (sel) COL_TEXT_ON else COL_TEXT
                drawCentered(canvas, popupChars[i], cell.centerX(), cell.centerY(), keyText)
            }
        }
    }
}
