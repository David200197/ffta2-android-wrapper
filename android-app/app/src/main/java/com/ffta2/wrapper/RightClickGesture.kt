package com.ffta2.wrapper

import android.annotation.SuppressLint
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.webkit.WebView

/** Clic derecho sobre el juego: con [armed] (boton RClick), el proximo toque lo es. */
class RightClickGesture(
    private val webView: WebView,
    private val onArmedChanged: () -> Unit
) : View.OnTouchListener {

    var armed = false
        set(value) {
            if (field == value) return
            field = value
            onArmedChanged()
        }

    private var armedGesture = false  // gesto consumido por el boton RClick
    private var downX = 0f
    private var downY = 0f

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouch(v: View, e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x
                downY = e.y
                armedGesture = armed
            }
            MotionEvent.ACTION_UP -> if (armedGesture) {
                armed = false
                rightClickAt(downX, downY)
            }
            // Si el sistema cancela el gesto, RClick sigue armado.
        }
        return armedGesture
    }

    /** x/y en pixeles del WebView; se pasan a la pagina como fraccion. */
    private fun rightClickAt(x: Float, y: Float) {
        if (webView.width == 0 || webView.height == 0) return
        webView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        webView.evaluateJavascript(script(x / webView.width, y / webView.height), null)
    }

    private fun script(fx: Float, fy: Float): String = """
(function(fx, fy){
  var v = window.visualViewport;
  var x = v ? v.offsetLeft + fx * v.width : fx * window.innerWidth;
  var y = v ? v.offsetTop + fy * v.height : fy * window.innerHeight;
  var t = document.elementFromPoint(x, y);
  if (!t) return;
  function ev(C, type, button, buttons) {
    return t.dispatchEvent(new C(type, {
      bubbles: true, cancelable: true, composed: true, view: window,
      clientX: x, clientY: y, button: button, buttons: buttons,
      pointerId: 1, pointerType: 'mouse', isPrimary: true
    }));
  }
  ev(PointerEvent, 'pointermove', -1, 0);
  ev(MouseEvent, 'mousemove', 0, 0);
  var mouse = ev(PointerEvent, 'pointerdown', 2, 2);
  if (mouse) ev(MouseEvent, 'mousedown', 2, 2);
  ev(MouseEvent, 'contextmenu', 2, 2);
  ev(PointerEvent, 'pointerup', 2, 0);
  if (mouse) ev(MouseEvent, 'mouseup', 2, 0);
  ev(MouseEvent, 'auxclick', 2, 0);
})($fx, $fy);
"""
}
