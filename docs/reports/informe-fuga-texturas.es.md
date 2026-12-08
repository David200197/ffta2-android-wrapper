# Informe: fuga de memoria de texturas WebGL en ffta2.dev (móvil)

**Fecha:** 2026-12-08
**Dirigido a:** desarrolladores de ffta2.dev
**Resumen:** durante los combates el juego crea texturas WebGL y, en las sesiones medidas, no las borra. La memoria de GPU crece hasta que el renderer se vuelve muy lento y puede morir. Este informe da las mediciones, qué está demostrado y qué no, y propuestas de solución. No tenemos el código fuente del juego, así que las soluciones son propuestas a verificar por su parte.

---

## 1. Entorno

| Elemento | Valor |
|---|---|
| Dispositivo | Samsung Galaxy A16 (SM-A165M), 4 GB de RAM, Android 14 |
| Cliente | App Android con un WebView que carga `https://ffta2.dev` (origen real) |
| Página | Layout de 1920×886 px CSS, `devicePixelRatio` limitado a 1 por nuestro wrapper |
| Medición | Contadores en la página que envuelven los métodos de `WebGLRenderingContext` / `WebGL2RenderingContext`, más `dumpsys meminfo` / `gfxinfo` nativos cada 5 s |
| Sesiones | Dos sesiones independientes: 232 s y 417 s, cada una con una batalla completa |

El wrapper solo limita el DPR y neutraliza `mix-blend-mode`. No toca la creación ni el borrado de texturas.

## 2. Comportamiento observado

### 2.1 Contadores del ciclo de vida de texturas (acumulados, vistos desde la página)

| | Sesión A (232 s) | Sesión B (417 s) |
|---|---|---|
| Llamadas a `createTexture` | 131 | 138 |
| Llamadas a `deleteTexture` | 17 | 16 |
| Texturas vivas al final | 114 | 122 |
| Pico de memoria GPU (`gfx`) | 1.282 MB | 1.474 MB |
| Pico de PSS del proceso | 1.398 MB | 1.586 MB |
| FPS mínimo en una ventana | 0 | 1 |

- En la sesión A, `deleteTexture` se llamó **0 veces** durante los primeros 195 s de combate. Las 17 bajas ocurrieron solo al cerrar la batalla.
- Durante el combate, las texturas vivas pasaron de unas 25 a 114–122, aproximadamente una textura nueva cada 2–4 segundos.
- Al salir de la batalla, unas 97 texturas seguían vivas en el menú y pasaban a la siguiente batalla (seguían contadas al empezar la segunda).

### 2.2 Correlación con la memoria de GPU

- Correlación entre memoria de GPU (`gfx`) y texturas vivas: **r ≈ 0,89** (41 pares de muestras, sesión A).
- Ajuste lineal durante el combate: **unos 9 MB de GPU por textura viva** (sesión B).
- 1920×886×4 bytes = 6,8 MB. Con cadena completa de mipmaps (×1,33) son unos 9,1 MB. Coincide con la pendiente, lo que sugiere que cada textura que se fuga es una capa del tamaño de la pantalla. **Esto es una hipótesis, no está demostrado.**
- La meseta del menú tras salir de una batalla (unos 650 MB) coincide con 97 × 6,8 MB.

### 2.3 Síntomas

- La memoria de GPU llega a unos 1,2–1,5 GB en un dispositivo de 4 GB.
- Los FPS son estables (53–59) en los primeros minutos de combate y luego caen: 32, 26, 18 y 11 FPS en la sesión B, con recuperación parcial cuando baja la memoria.
- En la sesión A, los últimos frames mostraron un único callback de `requestAnimationFrame` de 4,4 s y un hueco de unos 4,9 s entre frames. Después el renderer dejó de responder.
- Varias batallas seguidas acumularían las texturas que sobreviven y llegarían antes al mismo límite.

### 2.4 Qué se descartó

| Candidato | Evidencia |
|---|---|
| Fuga del heap de JS | Heap plano en unos 13–61 MB, 0 eventos de GC en la ventana |
| Crecimiento de memoria WebAssembly | 0 eventos de `memory.grow` |
| Framebuffers / renderbuffers | 0 creados |
| Buffers, programas, shaders | Constantes (5 / 5 / 10) |
| Throttling térmico | 34–36 °C, frecuencia de CPU estable |
| Datos de textura subidos por `texImage2D` | Solo unos 47–51 MB en total, una fracción pequeña del crecimiento |
| Subida por `texSubImage2D`, `texStorage2D/3D`, `texImage3D`, `copyTexImage2D`, `copyTexSubImage2D` | Todos los contadores en 0 |
| Contextos 2D, OffscreenCanvas, ImageBitmap | 0 |

## 3. Qué está demostrado y qué no

**Demostrado por las mediciones:**
- Se crean texturas de forma continua durante el combate y casi no se borran hasta cerrar la batalla.
- Algunas texturas sobreviven al cierre de la batalla y permanecen en el menú.
- La memoria de GPU sigue de cerca el número de texturas vivas.

**No demostrado (hace falta su código fuente para confirmarlo):**
- Qué ruta de código crea estas texturas (efecto por frame, capa, render target fuera de pantalla, captura/transición, etc.).
- Por qué ocupan unos 9 MB cada una. La explicación de capa a pantalla completa encaja con los números, pero la carga de contenido es invisible para nuestros contadores (solo un 4 % del crecimiento se ve por `texImage2D`). Las texturas podrían llenarse por una vía que no observamos, por ejemplo un Worker, un contexto creado antes de nuestra instrumentación o un `OffscreenCanvas` transferido a un worker.
- Si falta `deleteTexture` por completo o si las texturas se reemplazan manteniendo referencias.

## 4. Soluciones propuestas

1. **Emparejar cada `createTexture` con un `deleteTexture`.** Auditar dónde se crean texturas durante el combate (una cada 2–4 s) y liberarlas cuando termina el efecto, capa o escena que las posee.
2. **Reutilizar en vez de recrear.** Si se crea una textura de pantalla completa por transición o efecto, mantener un pequeño pool y volver a subir contenido a la misma textura (`texSubImage2D`) o renderizar sobre un render target fijo.
3. **Limpiar al terminar la batalla y al cambiar de escena.** Asegurar que ninguna textura, framebuffer o canvas creado para una batalla sobreviva al volver al menú. Tras salir de una batalla, el número de texturas vivas debería volver al que había antes de entrar (unas 25 en nuestras mediciones).
4. **Liberar pronto las texturas grandes.** Tras copiar el contenido de una textura a su destino final, borrarla (o llamar a `gl.deleteTexture` y poner la referencia a null para que pueda recolectarse).
5. **Añadir un contador de depuración.** Llevar `creadas − borradas` por propósito de textura y registrarlo en desarrollo. Un conteo que crece sin parar señala directamente el origen de la fuga.
6. **Opción de calidad para móvil (opcional).** Las GPU móviles llegan al límite de memoria mucho antes que las de escritorio. Una resolución interna de render más baja como ajuste ayudaría, pero debe hacerse dentro del juego: nuestro intento de reducir `canvas.width/height` desde fuera hizo que el juego escalara mal el mapa, porque el juego lee el tamaño del canvas para calcular su propia cámara/escala. Se incluye solo como contexto, no como petición de dar soporte a nuestro wrapper.

## 5. Cómo reproducirlo

1. Abrir el juego en Chrome DevTools (escritorio, o depuración remota en Android) y entrar en una batalla.
2. Envolver la creación y el borrado de texturas, por ejemplo:

```js
const P = WebGL2RenderingContext.prototype;
let created = 0, deleted = 0;
const c = P.createTexture, d = P.deleteTexture;
P.createTexture = function () { created++; return c.apply(this, arguments); };
P.deleteTexture = function (t) { deleted++; return d.call(this, t); };
setInterval(() => console.log('texturas vivas:', created - deleted), 5000);
```

   Envolver también `WebGLRenderingContext.prototype` si el juego usa WebGL1. Debe ejecutarse antes de que el juego cree su contexto (por ejemplo, desde un snippet de DevTools al cargar o una extensión en document start).
3. Jugar una batalla y ver cómo crece el conteo de texturas vivas en combate y se mantiene alto al volver al menú.
4. Spector.js o las herramientas de memoria GPU de Chrome pueden mostrar qué texturas están vivas y sus dimensiones, lo que debería identificar directamente dónde se crean.

## 6. Limitaciones de este informe

- Las mediciones vienen de un solo modelo de dispositivo (Samsung Galaxy A16, Android 14, WebView) y de dos sesiones.
- Los contadores solo ven llamadas hechas desde la página principal. Lo que ocurra en un Worker no se observa.
- Las cifras de memoria de GPU provienen de `dumpsys` de Android e incluyen toda la memoria de GPU de la app, no solo texturas. La atribución a texturas se apoya en la correlación y la pendiente indicadas arriba.

*Los logs originales (JSON por líneas, muestras cada 5 s) están disponibles bajo petición.*
