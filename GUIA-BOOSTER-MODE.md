# BOOSTER MODE + MANDO v4.5 — Guía de integración

Añade a tu wrapper el equivalente legal del **Game Booster de Samsung**: el
**Modo Prioridad** (silencia llamadas y notificaciones, excepto alarmas),
un **botón ⚡** en el menú radial del mando y un **panel de estado** con
temperatura, batería, memoria y modo de juego — como el panel azul de tu
captura.

La **v4.5** añade además los ajustes de botones pedidos: **ALT** en el menú
radial y en el mando virtual, ⏎/⚡ un poco más pequeños, **?** un poco más
grande, y la burbuja se convierte en **spinner** cuando el juego está
cargando un enlace (cerrando el acceso rápido o el mando si estaban
abiertos).

```
   ┌────────────────────────────────┐
   │ BOOSTER MODE                X  │
   │ ────────────────────────────── │
   │  (⏻)  Modo Prioridad  ACTIVADO │
   │       Silencia llamadas y      │
   │       notificaciones           │
   │ ────────────────────────────── │
   │  Temperatura   Buena · 36.4 °C │
   │  Batería       78% · Cargando  │
   │  Memoria       Buena · 2.1 GB  │
   │  Game Mode     Rendimiento     │
   │  Toca ⏻ · toca fuera p/ cerrar │
   └────────────────────────────────┘
```

---

## 1. Qué se entrega (5 archivos)

| Archivo | Estado | Destino en tu proyecto |
|---|---|---|
| `BoosterMode.kt` | **NUEVO** | `android-app/app/src/main/java/com/ffta2/wrapper/` |
| `GamepadOverlay.kt` | Modificado (completo) | `android-app/app/src/main/java/com/ffta2/wrapper/` |
| `MainActivity.kt` | Modificado (completo) | `android-app/app/src/main/java/com/ffta2/wrapper/` |
| `PatchWebViewClient.kt` | Modificado (completo) | `android-app/app/src/main/java/com/ffta2/wrapper/` |
| `AndroidManifest.xml` | Modificado (completo) | `android-app/app/src/main/` |

La carpeta `android-app/` de este paquete ya tiene la estructura idéntica a
la de tu proyecto: puedes copiar el contenido de `android-app/` sobre la
raíz de tu proyecto y sobrescribir (si hiciste cambios propios desde que
generaste el context.zip, aplica los cambios a mano con las listas de
abajo).

**No hay dependencias nuevas** (todo es framework Android) ni cambios en
`build.gradle`, `patch.js` ni `OptimalMode.kt`.

> Si ya aplicaste la **v4.4** (Booster solo): `BoosterMode.kt` y
> `AndroidManifest.xml` no cambiaron; los cambios nuevos de la v4.5 son
> SOLO los de la sección **2b** (en `GamepadOverlay.kt`,
> `MainActivity.kt` y `PatchWebViewClient.kt`).

---

## 2. Cambios exactos (por si prefieres aplicarlos a mano)

### AndroidManifest.xml
Una línea nueva junto a los otros permisos:

```xml
<uses-permission android:name="android.permission.ACCESS_NOTIFICATION_POLICY" />
```

Es un permiso **especial**: no sale diálogo al instalar. El usuario lo
concede una vez en *Ajustes → Apps → Acceso especial → No molestar*
(la app lo guía, ver flujo abajo).

### MainActivity.kt (v4.4: 5 cambios)
1. Import nuevo: `android.app.AlertDialog`.
2. Propiedad nueva `awaitingDndPermission` + **excepción en `onStop()`**
   para no cerrar el juego al ir a Ajustes (igual que el selector de ROM):
   ```kotlin
   if (awaitingDndPermission) return
   ```
3. En `onCreate()`, tras `OptimalMode.apply(this)`: `BoosterMode.apply(this)`
   y al final `maybeShowDndDialog()`.
4. En `onResume()`: `BoosterMode.apply(this)` (+ refresco del panel si
   vuelve de Ajustes con el permiso recién concedido).
5. En `onDestroy()`, al inicio: `if (isFinishing) BoosterMode.restoreIfNeeded(this)`
   — devuelve el DND del usuario a su estado original al cerrar de verdad
   (en el `recreate()` por renderer muerto NO se toca).

### 2b. Ajustes v4.5 (botones + spinner)

Sobre la v4.4, tres archivos cambian:

**GamepadOverlay.kt**
- Menú radial: de 7 a **8 botones** (45° entre ellos). Orden: ESC, ATK, ⏎,
  **ALT** (nuevo), mando, ⚡, ?, ✕. ALT envía la tecla **Alt izquierda**
  (`KEYCODE_ALT_LEFT`, scanCode 56) y se puede mantener pulsada como el
  resto de teclas.
- Mando virtual: arriba a la izquierda ahora hay **ESC | ALT** (una celda
  al lado de la otra).
- Tamaños (menú radial): ⏎ reducido a 0.66·r y ⚡ a 0.62·r (antes 0.85 en
  ambos, sobresalían), **?** agrandado a 0.85·r (antes 0.72).
- Nueva API pública `setLoading(loading: Boolean)`: mientras dura la carga
  de una página, la burbuja sustituye su punto central por un **arco
  giratorio** (spinner) y se cierra cualquier modo abierto (radial, mando,
  ayuda o panel ⚡). Al terminar, la burbuja vuelve a ser el puntero.
- La ayuda (?) documenta ALT y el spinner.

**MainActivity.kt** — el cliente se construye ahora con 2 callbacks más:

```kotlin
val client = PatchWebViewClient(
    this,
    onRenderProcessGone = { /* igual que antes */ },
    onLoadStarted = { gamepad.setLoading(true) },
    onLoadFinished = { gamepad.setLoading(false) }
)
```

**PatchWebViewClient.kt** — 2 parámetros opcionales nuevos (con valor por
defecto: no rompen nada si no se pasan), un `onPageStarted` nuevo y un
aviso al inicio de `onPageFinished`:

```kotlin
private val onLoadStarted: () -> Unit = {},
private val onLoadFinished: () -> Unit = {}
```

> Nota: la navegación interna de ffta2.dev (SPA, cambia de pantalla sin
> recargar) NO activa el spinner: solo las cargas reales de página
> (arranque, reload, enlaces externos tipo login de Discord).

### GamepadOverlay.kt (v4.4)
- Constructor con 3er parámetro opcional `onOpenDndSettings` (la Activity
  lo pasa para abrir Ajustes sin cerrar el juego).
- Menú radial: **⚡ BOOSTER** (en v4.5 son 8 botones, ver 2b):
  - iluminado azul = Modo Prioridad activo;
  - punto ámbar = falta el permiso "No molestar".
- Nueva vista `BoosterPanel` (el panel de la captura de arriba) con botón
  power estilo Samsung, filas de estado y refresco cada segundo.
- La ayuda (?) documenta el botón nuevo.

### BoosterMode.kt (nuevo)
Objeto singleton con toda la lógica:
- **DND**: guarda el filtro anterior, activa `INTERRUPTION_FILTER_ALARMS`
  ("todo silenciado excepto alarmas" — el texto exacto de Samsung), y lo
  restaura al cerrar. Con *self-healing*: si una sesión muere sin
  restaurar (kill del sistema), el siguiente arranque lo detecta y
  repara sin pisar cambios manuales del usuario.
- **Lecturas** para el panel (todas sin permisos): temperatura de batería,
  nivel/carga, RAM libre, ahorro de batería y modo de juego.
- **Preferencias** en `SharedPreferences("booster")`: `enabled`
  (botón ⚡), `dnd_applied`, `dnd_prev_filter`, `dnd_dialog_shown`.

---

## 3. Flujo de usuario

1. **Primera vez**: al abrir el juego aparece un diálogo explicando el
   Booster y el permiso "No molestar" → *"Abrir Ajustes"* → el usuario
   activa el toggle de la app en la lista → al volver al juego el Modo
   Prioridad ya está activo. **Solo se pregunta una vez en la vida de la
   app**; si responde "Ahora no", el permiso queda accesible desde el
   botón ⏻ del panel ⚡.
2. **Jugando**: doble toque en la burbuja → menú radial → **⚡** → panel
   Booster. El botón power enciende/apaga el Modo Prioridad al instante.
   Fuera del panel, el ⚡ del menú sigue mostrando el estado (lit = activo,
   ámbar = falta permiso).
3. **Al cerrar** (Home / recientes — tu semántica "minimizar = cerrar"):
   el DND del usuario se restaura automáticamente. Sus llamadas y
   notificaciones vuelven tal y como estaban.
4. La **media del juego** (audio) NO se ve afectada por el DND; las
   **alarmas también suenan** — igual que en Samsung.
5. **Cargando un enlace** (v4.5): la burbuja se vuelve un spinner y, si
   tenías abierto el acceso rápido o el mando, se cierran solos; al
   terminar la carga vuelve el puntero normal.

> **Variantes del filtro**: por defecto uso
> `INTERRUPTION_FILTER_ALARMS` ("solo alarmas", el más fiel a Samsung).
> Si prefieres dejar pasar contactos marcados como prioritarios, cambia
> una línea en `BoosterMode.kt`:
> `private val BOOSTER_FILTER = NotificationManager.INTERRUPTION_FILTER_PRIORITY`.

---

## 4. Qué SÍ y qué NO puede replicar una app (importante)

El Game Booster de Samsung es una **app del sistema firmada por el
fabricante**. Esto es lo que cualquier app normal puede y no puede:

| Función de Game Booster | ¿Replicable? | En tu app |
|---|---|---|
| Modo Prioridad (silenciar llamadas/notif., alarmas excepto) | **Sí**, con permiso DND | ✅ Este booster |
| Panel de estado (temperatura / batería / memoria) | **Sí** (lectura) | ✅ Este booster |
| Rendimiento sostenido (evitar estrangulamiento térmico) | **Sí**, por ventana | ✅ Ya lo tenías (`OptimalMode`) |
| Fijar 60 Hz, pantalla encendida | **Sí**, por ventana | ✅ Ya lo tenías (`OptimalMode`) |
| Mostrar el modo de juego elegido en el sistema | **Sí** (lectura, Android 12+) | ✅ Fila "Game Mode" del panel |
| **Pedir** GAME_MODE_PERFORMANCE | **No** — `setGameMode` es `@SystemApi`; el modo lo elige el usuario desde el Game Dashboard/Game Booster del sistema | ❌ Fila informativa |
| Subir frecuencias de CPU/GPU | **No** (root o app del sistema) | ❌ |
| Forzar gestión térmica | **No** (solo lectura) | ❌ |
| Matar apps de fondo para "liberar RAM" | **No** (y contraproducente) | Tu app ya hace lo mejor: muere por completo al minimizar y devuelve TODA su RAM |

Dicho de otra forma: tu "boost" real de FPS sigue siendo lo que ya tienes
(patch con `MAX_DPR 1.0`, `STRIP_BLENDS`, rendimiento sostenido, 60 Hz);
el Booster Mode añade la parte de **no ser interrumpido** y la
**monitorización**, que es lo que visualmente caracteriza a Game Booster.

---

## 5. Probarlo

```bat
dev.bat run
```

**Checklist rápido:**

1. Primera vez → aparece el diálogo Booster. "Abrir Ajustes" → activar el
   toggle de `ffta2` → volver al juego.
2. Burbuja → doble toque → ⚡ → panel: estado **ACTIVADO**, botón power
   azul. En el menú radial el ⚡ sale iluminado.
3. Mándate un WhatsApp desde otro móvil: no salta heads-up ni suena (las
   alarmas sí). El volumen multimedia del juego sigue igual.
4. ⏻ en el panel → "DESACTIVADO": las notificaciones vuelven al instante.
5. Minimiza el juego (Home) → el DND del sistema se restaura solo:
   ```bat
   adb shell dumpsys notification | findstr /i zen
   ```
   (busca `mZenMode` — con el booster activo verás el modo `ALARMS`
   mientras juegas, y tu modo original al salir).
6. Prueba de robustez: con el booster activo, fuerza la muerte del
   proceso desde Android Studio (terminate app) y reabre el juego →
   el arranque siguiente repara el DND huérfano.
7. **ALT (v4.5)**: doble toque en la burbuja → menú radial → 8 botones
   con ALT entre ⏎ y el mando. En el mando virtual, ESC y ALT están
   juntos arriba a la izquierda.
8. **Tamaños (v4.5)**: ⏎ y ⚡ ahora más discretos y **?** más grande —
   compáralos con la captura anterior.
9. **Spinner (v4.5)**: abre el mando (o el radial) y fuerza una carga
   real de página — p. ej. abre un enlace externo (login de Discord) o
   cierra y reabre la app: el modo se cierra solo y la burbuja gira
   mientras carga. Al terminar, la burbuja vuelve a su punto normal.

**Troubleshooting**

| Síntoma | Causa / fix |
|---|---|
| ⚡ con punto ámbar y "SIN PERMISO" | Falta conceder el acceso "No molestar": toca el power del panel → abre Ajustes. |
| El diálogo de primera vez no salió | Ya se preguntó una vez (flag `dnd_dialog_shown` en prefs "booster"). Se concede igualmente desde el panel ⚡. |
| Quiero re-preguntar el permiso | `dev.bat clear` (borra prefs) o desinstalar/reinstalar. |
| El DND no se restaura al salir | Mira `adb shell dumpsys notification | findstr /i zen`: si el usuario cambió el DND a mano durante la partida, el booster lo respeta (es a propósito). |
| Panel muy grande/pequeño en tu móvil | `BoosterPanel.onSizeChanged` usa `dp(320f)` ancho y `dp(196f)` alto máximos: ajusta esos dos valores. |
| El spinner no sale al moverte dentro del juego | Es normal: ffta2.dev es una SPA (navega sin recargar). El spinner solo aparece en cargas reales de página (arranque, reload, enlaces externos). |
| ⏎/⚡ siguen pareciéndome grandes/pequeños | `drawEnterIcon` (0.66·r) y `drawBoltIcon` (0.62·r) en `GamepadOverlay.kt`: sube o baja esos valores. El "?" está en `drawLabel` (0.85·r). |

---

## 6. Rollback

Devolver los 4 archivos originales (`MainActivity.kt`,
`GamepadOverlay.kt`, `PatchWebViewClient.kt`, `AndroidManifest.xml`) y
borrar `BoosterMode.kt`. La línea del permiso
`ACCESS_NOTIFICATION_POLICY` es inocua aunque se quede, pero por limpieza
quítala. Las preferencias "booster" desaparecen con `dev.bat clear`.

---

## 7. Detalles técnicos (por qué es seguro para tu sesión de juego)

- **No rompe "minimizar = cerrar"**: ir a Ajustes (desde el diálogo o el
  panel) marca `awaitingDndPermission` y el `onStop` no cierra el juego,
  exactamente igual que con el selector de ROM. Al volver, `onResume`
  aplica el Modo Prioridad si ya diste el permiso.
- **No rompe el `recreate()` por renderer muerto**: el estado DND vive en
  el objeto singleton (mismo proceso) + prefs, así que la Activity nueva
  no vuelve a guardar el filtro "prev" ni duplica nada.
- **DND huérfano imposible (casi)**: el filtro anterior se persiste ANTES
  de cambiarlo; si el proceso muere antes de restaurar, el siguiente
  arranque lo detecta y repara. Único caso límite: si el SO mata el
  proceso Y el usuario no reabre el juego nunca, el DND "solo alarmas"
  queda puesto hasta que lo apagues manualmente (igual que pasa si activas
  el DND a mano).
- **Coste en FPS: cero.** El panel solo refresca (y sondea batería/RAM,
  ~1 ms) cuando está abierto, 1 vez por segundo. Cerrado, no hay hilos,
  timers ni listeners vivos.
- **Spinner (v4.5): sin hilos ni timers.** El arco gira con
  `postInvalidateOnAnimation()` (solo mientras la burbuja está en
  pantalla y cargando) y se detiene solo al terminar la carga. La señal
  viene de `onPageStarted/onPageFinished` del WebView, así que no hay
  sondeo.
- **El spinner nunca se queda pillado**: si la Activity se recrea
  (renderer muerto durante una carga), la burbuja nueva arranca en modo
  puntero normal, y el `onPageFinished` del WebView nuevo (si volviera a
  cargar) siempre deja el spinner en false.
