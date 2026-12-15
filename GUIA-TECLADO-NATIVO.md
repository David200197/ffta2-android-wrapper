# TECLADO NATIVO v4.9.1 — Guía de integración

Sustituye el **teclado de Android** por un **teclado propio de la app (100% Kotlin, dibujado con Canvas)** cuando escribes dentro del juego (ffta2.dev). Al tocar un campo de texto ya no aparece el IME del sistema: aparece una capa sobre el juego, con el fondo oscurecido, la caja de texto **arriba de la pantalla** ("modo escribir") y el teclado **abajo**.

**Novedades de la v4.9.1** (sobre la v4.9):

1. **La tecla "OK" pasa a ser "Enviar"** — y no solo cambia el nombre: ahora hace el **Enter completo** (`keydown` Enter → `change` → `submit` del formulario → `keyup`), exactamente lo que el chat del juego espera de un teclado físico. En campos multilínea sigue insertando salto de línea (tecla de retorno).
2. **El IME de Android queda vetado del juego con TRES muros** — la v4.9 solo tenía uno (`onCreateInputConnection()` → `null`) y en algunos móviles (GBoard/Samsung OneUI) el teclado del sistema se colaba igual. Ahora: null + `onCheckIsTextEditor()` → `false` + un **watchdog** en `MainActivity` que cierra el IME al instante si sus insets aparecen en el juego.
3. **Diseño nuevo: el del teclado virtual JS descartado** (el VKB de patch.js v4.9) — paleta **azul noche** a juego con el mando flotante y el panel ⚡, caja de texto arriba con **título del campo**, teclado abajo, **ñ en la fila principal**, **3 capas** de símbolos (`abc` / `?123` / `=\<`), punto azul en las teclas con acentos, raya bajo la flecha MAYUS (corta = siguiente letra, ancha = bloqueado), línea de pista bajo el teclado y campos number/tel que abren directo en `?123`.
4. **Al cerrar, el campo ya NO pierde el foco** (sin `blur` espúreo): solo se dispara `change` si escribiste algo, como el diseño VKB.

```
   ┌──────────────────────────────────────────┐
   │  Escribe un mensaje…      3/120     [✕]  │  ← ARRIBA: título + contador
   │  Hero mágico▊                            │     + caja de texto + caret
   │                                          │
   │         (juego oscurecido ~55%)          │
   │                                          │
   ├──────────────────────────────────────────┤
   │   q  w  e  r  t  y  u  i  o  p          │
   │     a  s  d  f  g  h  j  k  l  ñ        │  ← ABAJO: teclado QWERTY es
   │   ⇧  z  x  c  v  b  n  m      ⌫         │     (3 capas: ?123 / =\<)
   │   ?123       ,    ESPACIO  .  Enviar     │
   │  Mantén una vocal para acentos · …       │
   └──────────────────────────────────────────┘
```

**NOTA: `patch.js` NO se toca para nada.** El puente JS del teclado es un script aparte, inyectado desde Kotlin (`NativeKeyboard.kt`), con su propio registro document-start.

---

## 1. Qué se entrega (4 archivos)

| Archivo | Estado | Destino en tu proyecto |
|---|---|---|
| `NativeKeyboard.kt` | **RENOVADO** (diseño VKB + Enviar) | `android-app/app/src/main/java/com/ffta2/wrapper/` |
| `KeyboardSupport.kt` | Modificado (completo) | `android-app/app/src/main/java/com/ffta2/wrapper/` |
| `PatchWebViewClient.kt` | Modificado (completo) | `android-app/app/src/main/java/com/ffta2/wrapper/` |
| `MainActivity.kt` | Modificado (completo) | `android-app/app/src/main/java/com/ffta2/wrapper/` |
| `README.md` / `README.es.md` | Modificados (sección nueva) | raíz |
| `tools/test-puente-teclado.js` | Actualizado (43 checks) | raíz del repo (test, no va a la APK) |

La carpeta `android-app/` de este paquete ya tiene la estructura idéntica a la de tu proyecto: puedes copiar su contenido sobre la raíz de tu proyecto y sobrescribir. **No hay dependencias nuevas** (todo es framework Android + la ya existente `androidx.webkit:webkit`) ni cambios en `build.gradle`, `AndroidManifest.xml` ni `patch.js`.

> Si aplicaste la v4.9 del teclado: esta la reemplaza. Vuelve a copiar los 4 archivos `.kt` (los cuatro cambian).

---

## 2. Cómo funciona (las 3 piezas)

### 2a. Puente JS (`NativeKeyboard.BRIDGE_JS`)

Un mini-script inyectado **document-start solo en ffta2.dev** (mismas reglas de origen que el patch), **separado de patch.js**:

- Escucha `focusin` / `focusout` / `click` de los `<input>`/`<textarea>`/contenteditable escribibles y avisa a Kotlin por `addJavascriptInterface` (`window.NativeKeyboardBridge`) con un JSON: valor actual, **título del campo** (placeholder / aria-label / name, como el VKB), **type** (number/tel → abre en `?123`), si es multilinea/password, maxLength y si es visible.
- `window.__nkSet(v)` escribe en el campo con el **truco del setter del prototipo** (`Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set`) + evento `input`: es lo que hace que **React vea el texto** (asignar `el.value` a pelo NO dispara el onChange de React).
- `window.__nkEnter(dirty)` — tecla **Enviar**: el Enter completo del diseño VKB:
  1. `keydown` (Enter, `keyCode` 13 vía getter),
  2. si hubo edición: evento `change`,
  3. si nadie hizo `preventDefault`: `form.requestSubmit()` (o evento `submit` del form como fallback),
  4. `keyup` (Enter).
- `window.__nkCommit(dirty)` — al cerrar con ✕ / velo / Atrás: dispara `change` **solo si escribiste algo**, y **NO hace blur**: el campo conserva el foco y el juego no ve un blur espúreo (el siguiente toque sobre el campo reabre el teclado).
- Guardas de UX ya resueltas en el lado JS:
  - **Autofocus al cargar la página** (sin toque del usuario) → NO abre el teclado (como hace Chrome).
  - **Inputs ocultos** → ignorados… salvo que el foco llegue por un toque real (así funcionan los capturadores ocultos de algunos emuladores).
  - **Anti-rebote**: al cerrar por el usuario se marca `window.__nkClosedAt`; si la página re-enfoca el campo programáticamente en los 900 ms siguientes (chats que "recapturan" el foco tras enviar), se ignora. Un toque real lo reabre.
  - **Click sobre un campo YA enfocado** reabre el teclado (focusin no se repite si el campo no perdió el foco).
  - Soporta **shadow DOM** (`composedPath` + `deepActive`) e **iframes**.

Red de seguridad (igual que el patch): registro document-start si el WebView lo soporta; si no, `lateInject()` lo inyecta al terminar la carga, y `onImeFallback()` lo inyecta si el WebView pide teclado antes de que el puente exista.

### 2b. Bloqueo del IME (`KeyboardSupport.kt` + `MainActivity.kt`) — los TRES muros

1. **`onCreateInputConnection()` devuelve `null`** cuando `blockIme=true` (páginas de ffta2.dev): Android no puede enlazar ningún IME. Los `KeyEvents` del mando y de teclados físicos (BT) siguen llegando igual.
2. **`onCheckIsTextEditor()` devuelve `false`** (v4.9.1): el `InputMethodManager` ni siquiera intenta arrancar el IME al tocar/ganar foco. Este muro cierra el agujero por el que GBoard/Samsung OneUI abrían el teclado **aunque la conexión fuese null**.
3. **Watchdog en `MainActivity.onKeyboardInsets`** (v4.9.1): si los insets del IME del sistema aparecen en una página del juego, se cierra **al instante** (`WindowInsetsController.hide(Type.ime())` en Android 11+, `InputMethodManager.hideSoftInputFromWindow` antes) con reintentos a 250/700 ms, sin desplazar el contenido ni mostrar el botón flotante. Garantía total: aunque un Chromium futuro encuentre otra vía, el teclado del sistema no se queda abierto en el juego.

Con `blockIme=false` (otras páginas dentro del WebView, p.ej. **el login OAuth de Discord**) todo sigue como en la v4.8: IME del sistema, sin extract-UI, Enter=Hecho, botón flotante de cerrar. El puente NO está inyectado en esos orígenes, así que sin el IME sería imposible hacer login.

### 2c. La capa (`NativeKeyboard.kt`) — diseño VKB "azul noche"

Overlay a pantalla completa sobre TODO (juego + mando), añadido a `outer` como última vista, en dos zonas:

- **ARRIBA de la pantalla** (sobre el velo): fila con el **título del campo** (azul #8FB2FF, mayúsculas, con "…" si no cabe) + **contador n/max** + botón **✕** (círculo #101A30 con borde #2C3A63; pulsado se vuelve azul), y debajo la **caja de texto** (fondo #090F1E, borde #2C3A63) con lo que llevas escrito, **caret azul** parpadeante, placeholder, passwords enmascarados (•) y auto-scroll para que SIEMPRE se vea el final.
- **ABAJO**: el teclado, una barra azul noche (#0A0F1D, 97%) a ancho completo con hairline superior, que respeta cutout y barra de navegación por insets. Dibujado 100% con Canvas como el mando (cero recursos, cero inflado de XML, cero impacto en los FPS del WebView).

**Paleta** (constantes `COL_*` en `KeyboardView`, sacadas del CSS del VKB descartado):

| Elemento | Color |
|---|---|
| Velo sobre el juego | `#030710` al 55% |
| Fondo del teclado / hairline | `#0A0F1D` (97%) / `#22325A` |
| Tecla normal / borde | `#1A2440` (94%) / `#2E3F6E` |
| Tecla pulsada | `#5F96FF` + borde `#8FC0FF` + texto blanco |
| Enviar / MAYUS activo / capa activa | fondo `#5F96FF`, borde `#8FC0FF`, texto `#04102A` |
| Caja de texto / borde / texto | `#090F1E` (94%) / `#2C3A63` / `#EAF1FF` |
| Título del campo / caret | `#8FB2FF` / `#5F96FF` |
| Pista bajo el teclado / ESPACIO | `#5D74A8` / `#9DB8E8` |
| Popup de acentos / fichas | `#101A30` / `#1A2440` |

**UX de teclas** (todo del diseño VKB):

- **QWERTY español con Ñ en la fila principal** (`a s d f g h j k l ñ`).
- **3 capas**: `abc` → `?123` (números + `@ # $ % & * - + ( )` + `= / \ : ; " ' ! ¡ ¿`) → `=\<` (`~ \` | • √ π ÷ × ¶ §` / `€ £ ¥ ¢ ^ ° « » — ·` / `[ ] { } < > … _ ® ™`) → `abc`.
- **Acentos por pulsación larga** en vocales, c y n; las teclas con acentos llevan un **punto azul** arriba a la derecha; el popup sale con la **opción base centrada sobre la tecla** (como GBoard) y en mayúsculas si MAYUS está activo: a→`á à ä â ã ª`, e→`é è ë ê`, i→`í ì ï î`, o→`ó ò ö ô õ º`, u→`ú ù ü û`, c→`ç`, n→`ñ`.
- **MAYUS**: 1 toque = mayúscula siguiente, doble toque = bloqueo. La flecha tiene una **raya debajo**: corta y semitransparente = apagado/siguiente, ancha y opaca = bloqueado. La tecla se vuelve azul cuando está activo.
- **RETROCESO mantenido**: auto-borrado (380 ms de espera + cada 70 ms).
- **Enviar** (campos de una línea): Enter completo + cierre. En multilínea: tecla de retorno (inserta `\n`).
- **Campos number/tel**: abren directo en la capa `?123`.
- **Línea de pista** bajo el teclado (capa abc): *"Mantén una vocal para acentos · MAYÚS ×2 = fija · RETROCESO mantenido = auto-borrado"*.
- Pulsación con háptica; deslizar entre teclas corrige la puntería.

**Ciclo de vida**: se cierra con ✕ / velo / gesto Atrás (`onBackPressed` lo atiende antes de navegar) / al perder el foco (focusout confirmado, con tolerancia de 280 ms para cambios de campo A→B) / al navegar la página (`onLoadStarted`). Al cerrar por el usuario se envía `change` (si hubo edición) y el campo conserva el foco.

---

## 3. Cambios exactos por archivo

### `KeyboardSupport.kt`
- `KeyboardWebView` gana `var blockIme`, `var onImeBlocked` y **`onCheckIsTextEditor()` devuelve `false` cuando `blockIme`** (v4.9.1). `onCreateInputConnection()` devuelve `null` con `blockIme`. El resto (banderas v4.8) queda intacto para las páginas ajenas al juego.
- `KeyboardCloseButton` no cambia (solo aparece con el IME del sistema, fuera del juego).

### `MainActivity.kt`
- Igual que la v4.9 (creación de `NativeKeyboard`, `install()` antes de `loadUrl()`, `onPageStarted`/`lateInject`, Atrás cierra primero el teclado, `blockIme` inicial).
- **NUEVO v4.9.1 — watchdog**: `onKeyboardInsets` detecta insets del IME en páginas del juego (`isGamePage()`) y llama a `killSystemIme()` (hide inmediato + reintentos a 250/700 ms). `hideImeNow()` usa `WindowInsetsController.hide(Type.ime())` en Android 11+ y `hideSoftInputFromWindow` antes.

### `NativeKeyboard.kt`
- Renovado por completo (diseño VKB): escenario arriba (título + contador + ✕ + caja) y teclado abajo, 3 capas, Enviar, hint, número/tel, `dirty` para el `change`, y `hideSystemIme()` de refuerzo al abrir.

### `PatchWebViewClient.kt`
- Igual que la v4.9: callbacks `onLoadStarted`/`onLoadFinished` con URL y helpers `isGameHost`/`isGameUrl`.

---

## 4. Ajustes rápidos (constantes)

| Qué | Dónde | Valor |
|---|---|---|
| Cuánto oscurece el juego | `NativeKeyboard.SCRIM_ALPHA` | `0.55f` |
| Animaciones abrir/cerrar | `NativeKeyboard.OPEN_MS` / `CLOSE_MS` | `210` / `150` ms |
| Alto de tecla | `KeyboardView.metrics()` | 9.3% del alto de pantalla, topado a 30–46 dp (horizontal), 52 dp (vertical) |
| Separación entre teclas | `KeyboardView.metrics()` | ~0.85% del alto de pantalla |
| Acentos (pulsación larga) | `KeyboardView.LONG_PRESS_MS` | `350` ms |
| Auto-repetición de ⌫ | `REPEAT_DELAY_MS` / `REPEAT_EVERY_MS` | `380` / `70` ms |
| Doble toque MAYUS | `DOUBLE_TAP_MS` | `300` ms |
| Colores | `KeyboardView` companion (`COL_*`) | tabla de arriba |
| Tecla "Enviar" | `KeyboardView.drawKey` (`Kind.ENTER`) | texto `"Enviar"` |
| Título de la caja | puente JS `label()` | placeholder / aria-label / name / "Escribir" |

---

## 5. Cómo probarlo (5 minutos)

1. `dev.bat run` (o Run desde Android Studio).
2. En el juego, abre el **chat** (o cualquier campo de texto) tocándolo:
   - ✅ NO aparece el teclado de Android; aparece la capa con el fondo oscurecido, la caja ARRIBA (con el título del campo) y el teclado ABAJO.
   - ✅ Si tu móvil es de los que "se colaba" el teclado del sistema: tampoco aparece (watchdog). Se ve un parpadeo de como mucho 1 frame si algún IME muy insistente lo intenta.
3. Escribe "héroe ñoño": mantén `a` → elige `á`; `ñ` está en la fila principal; `⇧` una vez → `H` mayúscula; `⇧ ⇧` → mayúsculas bloqueadas (raya ancha).
4. `?123` → símbolos; otra vez → `=\<`; otra vez → `abc`.
5. Mantén `⌫` → borra en bucle.
6. **`Enviar`** → el mensaje se envía en el chat del juego y la capa se cierra (aunque el juego re-enfoque el campo, el teclado no rebota).
7. Cierra con ✕, con el fondo oscuro y con el gesto Atrás; vuelve a tocar el campo → se reabre.
8. Toca el juego (fuera del campo) → la capa se cierra sola (el campo perdió el foco).
9. **Discord**: entra al login OAuth desde el juego → ahí sí sale el teclado del sistema (comportamiento buscado; el puente solo vive en ffta2.dev).
10. Si tienes teclado físico conectado, sigue funcionando igual (no pasa por el IME).

### Depuración
- `adb logcat -s NativeKeyboard` muestra la instalación del puente (`document-start=true/false`) y errores de JSON.
- Desde `chrome://inspect`: `window.__nkBridge` debe existir en la página del juego; `window.__nkOpen` vale 1 con el teclado abierto.
- Test del puente (43 checks): `node tools/test-puente-teclado.js` — cubre apertura, autofocus, cambio de campo, anti-rebote, Enter completo (change + submit), commit sin blur, number/tel, campos ocultos y no editables.

---

## 6. Problemas conocidos / límites

- El caret del teclado nativo es siempre al final del texto (no hay flechas para moverlo): en campos largos, toca borrar hasta el punto de edición. Si lo pides, se puede añadir una fila de ←/→.
- Los contadores en campos sin `maxlength` no se muestran (el HTML no declara límite).
- En iframes de ffta2.dev el foco puede reportarse dos veces (una por documento); la segunda llamada solo refresca el mismo valor: sin efecto visible.
- El popup de acentos se dibuja POR ENCIMA del borde superior del teclado (sobre el velo, igual que el diseño VKB): si algún fabricante recorta raro, saldría pegado dentro (funciona igual).
