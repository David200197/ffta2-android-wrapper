# ffta2-android-wrapper (v1.0.0)

![alt text](docs/graph.png)

App Android mínima (un WebView) que carga `https://ffta2.dev` real e inyecta, **antes de que cargue el bundle del juego**, un parche que derriba la pantalla *"Play on a PC"* y renderiza el layout de escritorio escalado al móvil.

> **Diseñado para:** login con Discord + multiplayer (todo funciona porque la app está sobre el origen real `ffta2.dev`) + iteración del parche **sin servidor ni Node.js**: editas `android-app/app/src/main/assets/patch.js`, compilas con `dev.bat run`, y el cambio viaja dentro del APK.
>
> **Incluye:** mando virtual flotante (estilo AssistiveTouch) con cruceta + teclado numérico + clic derecho, y selector de ROMs `.nds` integrado en el juego.

---

## Arquitectura (en 30 segundos)

```
┌──────────────────────────────────────────────────────────┐
│  App Android (WebView + GamepadOverlay)                  │
│                                                          │
│  1. El WebView pide https://ffta2.dev/                   │
│  2. PatchWebViewClient intercepta SOLO el HTML principal │
│     (shouldInterceptRequest + isForMainFrame)            │
│  3. Le inyecta <script>assets/patch.js</script>          │
│     justo después de <head>                              │
│  4. Devuelve el HTML parcheado al WebView                │
│  5. patch.js corre ANTES que el bundle del juego →       │
│     matchMedia parcheado + viewport 1280 + DPR capado    │
│                                                          │
│  6. GamepadOverlay dibuja encima del WebView:            │
│     burbuja flotante + cruceta + teclado numérico        │
│     inyectando KeyEvents reales al WebView               │
│                                                          │
│  Todo lo demás (JS/CSS/WS/OAuth/ROM) va directo a        │
│  ffta2.dev por el WebView, sin tocar.                    │
└──────────────────────────────────────────────────────────┘
```

- Solo se intercepta el **documento HTML principal** de `ffta2.dev`. JS, CSS, imágenes, el WebSocket `wss://server.ffta2.dev` y el flujo OAuth de Discord fluyen **normales** por el WebView sobre el origen real → login y multiplayer intactos.
- El parche vive **dentro del APK**, en `assets/patch.js`. Se empaqueta en cada build; no hay red, no hay cache, no hay servidor.
- **Sin Node.js, sin patch-server, sin archivos que descargar en runtime.**
- El **mando virtual** es 100% nativo (Kotlin + Canvas), no consume FPS del WebView y cada botón inyecta `KeyEvent`s con `scanCode` correcto (el juego ve un teclado de PC).
- La **carga de ROMs `.nds`** usa `WebChromeClient.onShowFileChooser()` para enganchar el botón *Choose ROM* del juego al selector nativo de Android.

---

## Requisitos (una sola vez)

1. **Android Studio** (gratis, ~1 GB) — solo para compilar el APK. Descarga: <https://developer.android.com/studio>
   - Al instalarlo, marca "Android SDK" y "Android SDK Platform" (te recomiendo SDK Platform 34).
   - No hace falta crear un proyecto; vas a **abrir** el que ya está acá.
2. **JDK 17** — Android Studio lo trae incluido (`C:\Program Files\Android\Android Studio\jbr`). Si no, `winget install Microsoft.OpenJDK.17`.
3. **adb (platform-tools)** — suele venir con Android Studio. Si no, `winget install Google.PlatformTools`.
4. **Opcional**: `dev.bat` (script de conveniencia incluido) para compilar/instalar/abrir con un solo comando.
5. **Opcional para sandbox web**: Node.js 18+ (`winget install OpenJS.NodeJS.LTS`) — solo si quieres probar el parche en Chromium de escritorio.

> **Node.js ya no es necesario para el flujo principal.** Puedes desinstalarlo (`winget uninstall OpenJS.NodeJS.LTS`) y borrar la carpeta `patch-server/` si aún la tienes.

---

## Puesta en marcha

### Camino rápido con `dev.bat` (recomendado)

1. Conecta el móvil por **USB** con **Depuración USB** activada (Ajustes → Opciones de desarrollador → Depuración USB). Acepta el diálogo "¿Permitir depuración?" en el teléfono.
2. Desde la raíz del proyecto:

```bat
dev.bat doctor      :: opcional: verifica Java, SDK, adb y dispositivo
dev.bat run         :: compila + instala + abre la app
```

La app carga `https://ffta2.dev` con el parche inyectado → ves el landing real, no "Play on a PC". Loguéate con Discord y juega.

> ¿Sin USB? Con la misma Wi-Fi, usa `dev.bat pair` (una vez, con el código de "Depuración inalámbrica") y luego `dev.bat connect IP:PUERTO`.

### Camino manual (Android Studio)

1. Android Studio → File → Open → selecciona la carpeta `android-app/`.
2. Espera a que sincronice Gradle (la primera vez baja ~500 MB de SDK/Gradle).
3. Conecta el móvil por USB con Depuración USB activa y acepta el diálogo.
4. Selecciona tu móvil en el dropdown de arriba y pulsa ▶ Run.

La app se abre y carga `ffta2.dev` con el parche.

¿Solo quieres un APK para pasar al teléfono? Build → Build Bundle(s)/APK(s) → Build APK(s) genera `app/build/outputs/apk/debug/app-debug.apk` (o `dev.bat apk`, que además lo copia a `apk/ffta2-debug.apk`). Activa "Orígenes desconocidos" en el móvil e instálalo.

### Logueate con Discord y juega

Pulsa *Continue with Discord*. El WebView abre el OAuth de Discord, vuelve a `ffta2.dev/auth/discord/callback`, el servidor de ffta2.dev valida tu sesión, y quedas logueado. El WebSocket del multiplayer conecta directo a `wss://server.ffta2.dev`. Todo como en PC.

### Cargar tu ROM `.nds`

Dentro del juego, al pulsar *Choose ROM* se abre el selector nativo de archivos de Android. Navega hasta tu `.nds` (o `.zip`) y selecciónalo. El juego lo recibe vía `<input type="file">` sin intervención extra.

> Necesitas tu ROM legal de Final Fantasy Tactics A2 (US/EU). La app no la incluye ni la facilita.

### Mando virtual (GamepadOverlay)

Al abrir la app verás una **burbuja blanca flotante** (estilo AssistiveTouch) en un lateral. Se puede arrastrar y se pega al borde más cercano.

- **Doble toque en la burbuja** → activa el modo mando.
- **Panel izquierdo**: cruceta de movimiento (Q W E / A D / S) + botón *Esc* arriba-izquierda.
- **Panel derecho**: teclado numérico 1..9 + botón de **clic derecho** (dispara `contextmenu` en el último punto tocado).
- **Panel inferior centro**: botón **X** → vuelve a la burbuja.
- **Switch Clásico / Moderno**:
  - **Clásico**: `WASD` para moverse, `E` para esperar.
  - **Moderno**: flechas del teclado para moverse, `W` para esperar.
- Se guarda la preferencia en `SharedPreferences` ("gamepad").
- **Multitouch**: cada dedo es independiente. Deslizar por la cruceta cambia de dirección sin soltar (auto-repeat a 45 ms tras 450 ms de delay).

Los toques que **no** caen sobre un botón del mando pasan al juego, así que puedes tocar el mapa/UI con el mando activo.

### Teclado nativo (v4.9.1) — en el juego, el teclado de Android ya NO se abre

Al tocar un campo de texto del juego (chat, búsqueda…) **no aparece el teclado de Android**: se abre un teclado propio de la app, 100% Kotlin, como una capa sobre el juego. El aspecto es el del teclado virtual JS descartado de patch.js v4.9: paleta **azul noche**, a juego con el mando flotante y el panel ⚡.

- El fondo se **oscurece** y **arriba de la pantalla** hay una **caja de texto** con lo que vas escribiendo (título del campo, caret parpadeante, placeholder, contador n/max): un “modo escribir” para concentrarte, sin que el layout del juego se mueva. El teclado ocupa la parte de abajo.
- **QWERTY español** con **ñ en la fila principal** y **3 capas** (`abc` / `?123` / `=\<`): acentos con pulsación larga (á à ä â ã ª… — las teclas con acentos llevan un punto azul), ⇑ (1 toque = mayúscula siguiente, doble toque = bloqueo, indicado con la raya bajo la flecha), borrado con auto-repetición, línea de pista bajo las teclas y la tecla azul **Enviar** (Enter completo: `keydown` → `change` → `submit` del form → `keyup`, y cierra; en campos multilínea inserta salto de línea). Los campos number/tel abren directo en `?123`.
- Se cierra con el botón **✕**, tocando el fondo oscuro, con el gesto **Atrás** o solo con tocar el juego (al perder el foco). El campo **conserva el foco** (sin blur espúreo). El texto se escribe en el campo real con el truco del setter nativo + evento `input`, así que **React lo ve igual que si teclearas**.
- **El IME del sistema queda vetado del juego** por tres muros: `onCreateInputConnection()` devuelve `null`, `onCheckIsTextEditor()` devuelve `false` y un **watchdog** en `MainActivity` lo cierra al instante si algún Chromium/IME (GBoard/Samsung OneUI) consigue abrirlo igualmente.
- **Solo en ffta2.dev**: el login OAuth de Discord (otra página dentro del WebView) sigue usando el teclado del sistema, que allí es necesario.
- Ver [GUIA-TECLADO-NATIVO.md](GUIA-TECLADO-NATIVO.md) para el detalle técnico (puente JS, bloqueo del IME, ajustes de color/tamaño).

---

## Iterar el parche (sin servidor, sin Node)

Todo el parche vive en un único archivo:

```
android-app/app/src/main/assets/patch.js
```

Flujo:

```bat
:: 1. editas android-app\app\src\main\assets\patch.js en tu editor
:: 2. guardas
dev.bat run
:: → gradlew installDebug reempaqueta los assets → APK nuevo → instala → abre
```

Cada `dev.bat run` reconstruye el APK con el `patch.js` actual. `installDebug` reemplaza el APK instalado, así que la app ejecuta el JS nuevo. No hay cache de por medio — el parche se sirve siempre desde `assets/` del APK instalado.

### Parámetros útiles en `patch.js`

```js
const CONFIG = {
  LAYOUT: 'desktop',        // 'desktop' (monitor virtual) o 'mobile' (CSS nativo del juego)
  DESKTOP_WIDTH: 1920,      // ancho del monitor virtual en px CSS
  DESKTOP_CSS: true,        // reescribe @media (pointer:coarse) en el CSSOM
  HOVER_STYLES: false,      // activa :hover de escritorio (desaconsejado en táctil)
  LOCK_ZOOM: true,          // congela la escala (mín=máx, user-scalable=no)
  MAX_DPR: 1.0,             // tope de devicePixelRatio (fix de FPS, ver abajo)
  STRIP_BLENDS: true,       // neutraliza mix-blend-mode (fix de GPU móviles Mali)
  FRAME_CAP: 0,             // 0 = sin límite; 30 = limita rAF a ~30 fps (experimental)
};
```

**Fix de FPS (v4.2)**: el juego dimensiona sus canvas como `cssPx * dpr` y con el DPR real del móvil (~2.8125) crea texturas de ~180 MB y baja los FPS. `MAX_DPR = 1.0` reduce eso 7.9×; como es pixel-art con `image-rendering: pixelated` la pérdida visual es mínima. Si el HUD se ve muy blando, prueba `1.25`.

**Fix de GPU (v4.2)**: `STRIP_BLENDS = true` neutraliza `mix-blend-mode` (los 2 canvas con `plus-lighter` del juego), que obliga al compositor móvil a crear superficies intermedias — carísimo en GPUs Mali de gamas de entrada (Galaxy A16 y similares).

**Frame cap experimental**: `FRAME_CAP = 30` limita `requestAnimationFrame` para dar "30 estables" en vez de 60 con bajones a 15. ⚠️ Si el juego liga su lógica a rAF, podría correr a media velocidad; vuelve a `0` si pasa.

Si sospechas que un cambio no llegó (por un build incremental raro), fuerza un rebuild limpio:

```bat
dev.bat clean
dev.bat run
```

---

## Depuración avanzada (ver consola del juego desde tu PC)

La app llama `WebView.setWebContentsDebuggingEnabled(true)` en builds debug. Conecta el móvil por USB y en Chrome de tu PC abre:

```
chrome://inspect/#devices
```

(o `dev.bat inspect` que te genera el hipervínculo directo). Verás el WebView de ffta2 → *inspect*. Tienes consola, DOM, red, todo. El banner azul `[ffta2-wrapper] patch cargado` confirma que el parche corrió.

---

## Herramienta de métricas (solo dev)

Para diagnosticar problemas de rendimiento (p.ej. **"el combate empieza fluido y a los minutos bajan mucho los FPS"**) sin tocar el APK ni `patch.js`. El colector (`metrics.js`, en la raíz del proyecto) se **inyecta por Chrome DevTools Protocol** (el mismo canal que usa `shot-html`) solo mientras corre el comando; en producción simplemente no existe.

### Flujo de uso

1. Conecta el móvil por USB (o Wi-Fi con `dev.bat connect`), abre el juego y entra a tu partida.
2. En el PC: `dev.bat metrics` (o `dev.bat metrics 2` para sondeo cada 2 s). Verás una línea de estado por ciclo.
   - **v2 — experimento de viewport**: `dev.bat metrics --vw 1280` fuerza un ancho CSS de 1280 px (la página se recarga sola al arrancar la sesión) para medir si la fuga de memoria GPU baja con menos píxeles. Solo vive mientras corre el comando: Ctrl+C y todo vuelve a la normalidad.
   - **v2, experimento de viewport**: `dev.bat metrics --vw 1280` fuerza un ancho CSS de 1280 px (la página se recarga sola al arrancar la sesión). Útil para medir si la fuga de memoria GPU baja con menos píxeles. Solo vive mientras corre el comando: al hacer Ctrl+C todo vuelve a la normalidad.
3. **Juega y reproduce el problema.** Opcional: `adb shell svc power stayon usb` para que la pantalla no se apague.
4. Marca momentos clave desde **otra** consola: `dev.bat metrics-mark inicio combate`, `dev.bat metrics-mark empeoro`, etc.
5. Al terminar: **Ctrl+C**. Todo queda en `metric.log` (raíz del proyecto, JSON-lines, se acumula entre sesiones).
6. `dev.bat metrics-view` → resumen con línea de tiempo y hallazgos automáticos (caída de FPS, crecimiento de memoria, throttling térmico…).
7. **Entrega `metric.log` completo a tu IA** para el análisis fino; cada campo está documentado abajo.

> La sesión termina sola si cierras/minimizas la app (minimizar = cerrar). El comando detecta recargas de página y renderer muerto, y se recupera solo.

### Qué mide cada campo

**Muestras `js`** (una por ventana de ~5 s, medidas dentro de la página):

| Campo | Significado |
|-------|-------------|
| `fps` / `f1` | FPS medios de la ventana y **peor segundo completo** (bajones puntuales) |
| `gp95` / `gmax` | Percentil 95 y máximo de separación entre frames en ms (jank) |
| `rn` / `rms` / `rmx` | Nº de callbacks rAF y ms totales/máximos de ejecución → si `rms` crece con el tiempo, **el trabajo por frame crece** |
| `lt` / `ltm` | Long tasks (>50 ms): nº y ms totales (bloqueos del hilo principal) |
| `hu` / `ht` / `hl` | Heap JS usado/total/límite en MB; subida continua = **leak de JS** |
| `gc` | GCs mayores detectados en la ventana (caídas bruscas de `hu`) |
| `dom` | Nodos DOM totales (crecimiento = leak de DOM) |
| `cvn` / `cvmb` / `cvr` | Nº de canvas, MB de backing-store (ancho·alto·4) y si alguno **cambió de tamaño** |
| `ts` / `ti` | setTimeout/setInterval activos (crecimiento = leak de timers) |
| `la` / `lr` / `ln` | add/removeEventListener de la ventana + neto (crecimiento = leak de listeners) |
| `law` / `ltg` / `lte` | *(v2)* listeners añadidos en la ventana, **top-3 por objetivo** (`"canvas:210,document:12"`) y **por tipo** en window/document (`"pointermove:180"`) |
| `tc`/`td`/`tl` · `fc`/`fd`/`fl` · `rc`/`rd`/`rl` · `bc`/`bd`/`bl` · `pc`/`pd`/`pl` · `sc`/`sd`/`sl` · `vc`/`vd`/`vl` | *(v2)* objetos WebGL acumulados **creados/borrados/vivos** (texturas, framebuffers, renderbuffers, buffers, programs, shaders, vertex arrays). `tl`/`fl` creciendo en combate = objetos GL sin liberar |
| `tx` / `txb` | *(v2)* llamadas `texImage2D` de la ventana y **MB estimados subidos a la GPU** |
| `tsx` / `tsxb` / `tst` | *(v2)* idem `texSubImage2D` y llamadas `texStorage2D` |
| `g2` / `osc` | *(v2)* contextos 2D y `OffscreenCanvas` acumulados |
| `wmb` / `wg` | Memoria WebAssembly seguida en MB (¡el núcleo del emulador NDS!) y KB crecidos |
| `ib` / `ab` / `ac` / `gl` | Acumulados: `createImageBitmap`, `AudioBufferSourceNode.start`, `AudioContext`, contextos WebGL creados |
| `wsn` / `wso` | WebSockets totales / abiertos |
| `med` / `res` | Elementos `audio\|video` y entradas de `performance.getEntriesByType('resource')` |
| `vis` / `evs` | `visibilityState` y eventos de la ventana (visibilidad, `webglcontextlost`…) |
| `pf` | Último FPS del medidor de `patch.js` (cruce de verificación) |

**Muestras `native`** (una por ciclo de sondeo, medidas por adb):

| Campo | Significado |
|-------|-------------|
| `pss` / `gfx` / `jav` / `nheap` | PSS total, memoria **Graphics (GPU)**, Java Heap y Native Heap en MB (`dumpsys meminfo`) |
| `cpu` / `cpuM` / `cpuR` / `cpuN` | *(v2)* CPU % real de **todos** los procesos del paquete por delta de `/proc/<pid>/stat` (`dumpsys cpuinfo` daba 0 % casi siempre en el A16), desglosada en proceso **main** vs **renderer** (sandboxed/privileged) y nº de procesos. El % es relativo a UN núcleo: superar 100 en un 8-core es normal |
| `temp` | Temperatura de batería en °C (`dumpsys battery`) |
| `thm` | Estado térmico si el dispositivo lo reporta (none/light/moderate/…) |
| `fmin` / `fmax` | Frecuencias actuales de los cores en kHz — **si `fmax` cae con `temp` subiendo, hay throttling térmico** |
| `janky` / `p95` | Frames janky y percentil 95 de la UI nativa (`dumpsys gfxinfo`) |

**Otras líneas:** `session` (dispositivo, pid, offset de reloj), `env` (foto inicial: `canvasCheck()` del parche, dpr, hilos — útil para verificar si el tope DPR llegó a tiempo), `ev` (eventos: `wasm-grow`, `js-error`, `webglcontextlost`, marcas in-page) y `mark` (tus marcas manuales).

### Interpretación rápida

| Patrón en metric.log | Conclusión típica |
|----------------------|-------------------|
| FPS bajan + `fmax` cae + `temp` sube | **Throttling térmico** (el chip se protege) |
| FPS bajan + `hu`/`pss`/`dom`/`ts` crecen sin parar | **Leak** (JS, DOM, timers o listeners) |
| FPS bajan + `rms`/`lt` crecen con memoria estable | El juego/emulador **acumula trabajo por frame** |
| `gfx` crece sin parar | **Fuga de memoria GPU** (canvas/WebGL sin liberar) |
| `gfx` crece **y** `tl`/`fl` crecen | La fuga GPU son **objetos GL del juego** sin liberar (texturas/framebuffers) |
| `gfx` crece pero `tl`/`fl` estables | Acumulación **interna del renderer** (caché de raster/texturas de Chromium), no del juego — probar `--vw` para reducir píxeles |
| `txb` enorme por ventana con vivos estables | **Churn de texturas**: el juego re-sube texturas constantemente |
| `cpuM`/`cpuR` crecen con el tiempo | El coste de CPU sube (main = wrapper, renderer = juego) |
| `wg` > 0 repetido / `wmb` crece | El emulador crece su **memoria WASM** (estado del juego) |
| `webglcontextlost` en `ev` | La GPU mató el contexto (memoria GPU agotada) |

---

## Cómo funciona el bypass

`ffta2.dev` bloquea el móvil con UNA condición client-side:

```js
if (matchMedia('(pointer: coarse)').matches &&
    matchMedia('(max-width: 63.98rem) and (pointer: coarse)').matches) {
    mostrar "Play on a PC";   // y el juego no carga
}
```

El parche:

1. Sobreescribe `window.matchMedia` para que cualquier query con `pointer: coarse` devuelva `matches: false` y cualquier `pointer: fine` devuelva `true`.
2. Reescribe las reglas `@media (pointer: coarse)` del CSS del juego en el CSSOM → el motor CSS del WebView también ve un puntero "no táctil".
3. Fuerza `width=1920` en el viewport meta para que el CSS del juego se renderice como en un monitor y el navegador lo encoja para caber en el móvil.
4. Capa `devicePixelRatio` y `mix-blend-mode` para mantener los FPS en móviles de gama de entrada.

No toca `userAgent` (solo lo fija a Chrome desktop en WebSettings), no toca el servidor, no rompe OAuth ni el WS.

---

## Comandos de `dev.bat`

### Compilar / instalar

| Comando    | Descripción                                                     |
|------------|-----------------------------------------------------------------|
| `run`      | Compila + instala + abre la app en el teléfono **(el de todos los días)** |
| `build`    | Compila el APK debug                                            |
| `install`  | Compila + instala (sin abrir)                                   |
| `release`  | Compila APK release                                             |
| `apk`      | Compila y copia el APK a `.\apk\ffta2-debug.apk`                |
| `clean`    | `gradlew clean`                                                 |
| `uninstall`| Desinstala la app del teléfono                                  |

### App en el teléfono

| Comando     | Descripción                                                    |
|-------------|----------------------------------------------------------------|
| `launch`    | Abre la app                                                    |
| `stop`      | Cierra la app                                                  |
| `restart`   | Cierra y vuelve a abrir (recarga la página)                    |
| `logs`      | Logcat solo de tu app (Ctrl+C para salir)                      |
| `logs-all`  | Logcat completo con filtro opcional: `dev.bat logs-all chromium` |
| `inspect`   | Abre `chrome://inspect/#devices` (Chrome/Edge) para depurar el WebView |
| `shot`      | Captura de pantalla → `.\screenshot\screenshot-YYYYMMDD-HHMMSS.png` |
| `shot-html` | Vuelca HTML+CSS+JS del viewport (vía CDP por adb) → `.\screenshot\html-<stamp>\` con `context.md` listo para LLM |
| `clear`     | Borra los datos de la app (sesión Discord, storage, etc.)      |

### Dispositivo

| Comando            | Descripción                                           |
|--------------------|-------------------------------------------------------|
| `devices`          | Lista dispositivos adb                                |
| `pair`             | Vincula por Wi-Fi (Depuración inalámbrica → código)   |
| `connect IP:PORT`  | Conecta por Wi-Fi                                     |
| `disconnect`       | Desconecta dispositivos Wi-Fi                         |

### Sandbox web (Playwright, `web-sandbox\`)

| Comando                 | Descripción                                                 |
|-------------------------|-------------------------------------------------------------|
| `sandbox`               | Levanta el sandbox (`npm start`; hace `npm install` si falta). Acepta args: `dev.bat sandbox --shot` |
| `shot-html-desktop`     | Captura DOM+CSS+JS de `ffta2.dev` en Chromium desktop (Playwright) con `patch.js` inyectado. Útil para iterar sin teléfono |

### Métricas de rendimiento (solo dev; **no** toca el APK ni `patch.js`)

| Comando         | Descripción                                                  |
|-----------------|--------------------------------------------------------------|
| `metrics`       | Graba FPS/jank/heap/canvas/PSS/CPU/temperatura a `metric.log` mientras juegas. Ctrl+C para parar. Opcional: segundos de sondeo (2–30): `dev.bat metrics 2`. **v2**: texturas/framebuffers GL vivos, MB subidos a GPU, listeners por objetivo y CPU main/renderer. Experimento de viewport: `dev.bat metrics --vw 1280` (recarga la página; solo vive esta sesión) |
| `metrics-mark`  | Anota un evento con hora en `metric.log`, desde **otra** consola mientras corre `metrics`: `dev.bat metrics-mark inicio combate` |
| `metrics-view`  | Resumen + hallazgos automáticos de la última sesión (todas: `dev.bat metrics-view all`) |

Ver [Herramienta de métricas](#herramienta-de-métricas-solo-dev) abajo.

### Otros

| Comando  | Descripción                                     |
|----------|-------------------------------------------------|
| `doctor` | Revisa Java, SDK, adb y dispositivo             |
| `help`   | Esta ayuda                                      |

---

## Problemas comunes

| Síntoma | Causa / fix |
|---------|-------------|
| La app abre pero ffta2.dev se ve "en blanco" / sin parchear | Revisa `chrome://inspect` y busca el banner `[ffta2-wrapper] patch cargado` en la consola. Si no está, el HTML no se interceptó: comprueba que `PatchWebViewClient.shouldInterceptRequest` recibe `isForMainFrame=true` para `ffta2.dev`. |
| Sigue apareciendo "Play on a PC" | El parche no se inyectó a tiempo. Mismo chequeo que arriba. Si el banner aparece pero la puerta también, edita `patch.js` y confirma que la regex de `pointer: coarse` coincide con lo que consulta el juego. |
| Cambié `assets/patch.js` y no veo el cambio | `dev.bat clean` y `dev.bat run` para forzar rebuild completo. `dev.bat run` por sí solo reempaqueta, pero un build incremental raro podría reusar el APK. |
| Discord: "Invalid redirect_uri" | No debería pasar (la app carga el origen real `ffta2.dev`). Si pasa, es que algo interceptó el flujo OAuth — revisa que `shouldInterceptRequest` solo toca el main frame de `ffta2.dev` (ya lo hace). |
| Las cookies de sesión no persisten entre arranques | `CookieManager.setAcceptCookie(true)` ya está. En Android 11+, las cookies sobreviven reinstalaciones de la app. |
| Cleartext traffic not permitted | No aplica: la app solo habla HTTPS con `ffta2.dev`. `usesCleartextTraffic="true"` está en el Manifest por si acaso, pero ya no hay HTTP plano. |
| El texto en vertical es muy chico | En `patch.js` baja `DESKTOP_WIDTH` a `1024`. O pellizca para ampliar (`maximum-scale=4` con `LOCK_ZOOM: false`). |
| FPS bajos en gamas de entrada (Galaxy A16, Mali-G52) | Verifica que `MAX_DPR: 1.0` y `STRIP_BLENDS: true` estén activos en `patch.js`. Ejecuta `__ffta2Patch.canvasCheck()` en la consola de `chrome://inspect` en partida: si los ratios backing/CSS salen ~2.8, el tope DPR no llegó a tiempo (rebuild limpio). |
| FPS que se degradan con el tiempo (bien al inicio, peor a los minutos) | Graba una sesión con `dev.bat metrics` (ver [Herramienta de métricas](#herramienta-de-métricas-solo-dev)), marca el inicio del combate con `metrics-mark` y entrega `metric.log` a tu IA: distingue throttling térmico, leak de memoria, fuga de texturas GPU o trabajo acumulado por frame. |
| El zoom se activa solo con toques rápidos | Ya desactivado en `MainActivity` (`setSupportZoom(false)`) y en `patch.js` (`LOCK_ZOOM: true`). |
| El botón "Choose ROM" no responde | `MainActivity` ya implementa `WebChromeClient.onShowFileChooser()`. Si falla, prueba `dev.bat clear` y reinicia. |
| No tengo Android Studio | Compila una vez en cualquier máquina, pasa el `app-debug.apk` al móvil e instálalo. O usa el `dev.bat apk` para generar el APK. |
| `dev.bat` dice "No encuentro un JDK compatible" | Instala JDK 17: `winget install Microsoft.OpenJDK.17`. O abre Android Studio una vez para que se registre su JBR. |
| `dev.bat` dice "No encuentro adb" | `winget install Google.PlatformTools`. O instala Android Studio, que lo incluye. |

---

## Estructura del proyecto

```
ffta2-android-wrapper/
├── README.md                   ← este archivo
├── dev.bat                     ← wrapper de dev.ps1 (doble-click / consola)
├── dev.ps1                     ← CLI: build, install, run, logs, shot, shot-html, metrics…
├── metrics.js                   ← colector de metricas (solo dev; lo inyecta "dev metrics" via CDP)
├── apk/
│   └── ffta2-debug.apk         ← (generado por "dev.bat apk")
├── screenshot/                 ← capturas PNG y volcados HTML+CSS+JS
├── android-app/                ← ábrelo en Android Studio si prefieres la GUI
│   ├── settings.gradle
│   ├── build.gradle
│   ├── gradle.properties
│   ├── gradlew / gradlew.bat
│   ├── gradle/wrapper/
│   │   ├── gradle-wrapper.jar
│   │   └── gradle-wrapper.properties
│   └── app/
│       ├── build.gradle
│       └── src/main/
│           ├── AndroidManifest.xml
│           ├── assets/
│           │   └── patch.js                ← EL PARCHE (editable, único archivo)
│           ├── java/com/ffta2/wrapper/
│           │   ├── MainActivity.kt         ← WebView + selector de ROM + window setup
│           │   ├── PatchWebViewClient.kt   ← intercepta HTML + inyecta patch.js
│           │   ├── GamepadOverlay.kt       ← mando virtual flotante (Canvas + KeyEvents)
│           │   ├── KeyboardSupport.kt      ← KeyboardWebView (bloquea el IME en el juego)
│           │   └── NativeKeyboard.kt       ← teclado propio v4.9.1 (capa + puente JS)
│           └── res/values/strings.xml
└── web-sandbox/                ← replica PatchWebViewClient en Playwright (Chromium)
    ├── package.json
    ├── sandbox.js              ← modo interactivo / --shot
    ├── shot-html-desktop.js    ← vuelca DOM+CSS+JS a ../screenshot/html-desktop-*
    └── inject.test.js          ← test unitario de la inyección HTML
```

`patch-server/` y cualquier dependencia de Node.js han sido eliminados del flujo principal. Si tenías una copia antigua del proyecto, bórrala.

---

## Créditos

**Todo el mérito de la adaptación del juego original al navegador es de floodvalve, autor de [ffta2.dev](https://ffta2.dev).** El cliente del juego, su multijugador y todo lo que realmente juegas es obra suya.

Este proyecto (`ffta2-android-wrapper`) es solo un envoltorio Android no oficial alrededor de su sitio: no contiene, copia ni redistribuye el juego. Únicamente carga el `https://ffta2.dev` real en un WebView y adapta cómo se presenta en un móvil (layout, mando virtual, teclado nativo). Sin su trabajo nada de esto existiría, así que apoya el proyecto original.

El juego original, *Final Fantasy Tactics A2: Grimoire of the Rift*, fue desarrollado y publicado por Square Enix para Nintendo DS; todos los derechos sobre él pertenecen a sus respectivos dueños.

---

## Notas legales / de juego

- Necesitas tu ROM `.nds` de Final Fantasy Tactics A2 (US/EU) para desbloquear el contenido del juego, igual que en PC. La app no lo incluye ni lo facilita.
- Esto es un wrapper de navegador para acceder a `ffta2.dev` desde un dispositivo que el juego no soporta oficialmente. No modifica el juego ni da ventajas; solo cambia cómo tu dispositivo se presenta al CSS/JS del cliente.