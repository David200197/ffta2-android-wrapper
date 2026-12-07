# Propuesta: soporte móvil nativo para ffta2.dev

> **Dirigido a:** el autor/mantenedor de ffta2.dev
> **Objetivo:** que el sitio se pueda jugar en celulares *de forma nativa*, para que los wrappers no oficiales ya no tengan que inyectar scripts para esquivar limitaciones del sitio.
> **Restricción dura:** **el modo desktop no debe cambiar en absoluto.** Todo lo que se propone aquí se activa solo en dispositivos táctiles (o por una opción explícita del usuario).

---

## 1. Resumen

Mantengo un pequeño wrapper para Android (un `WebView` que abre `https://ffta2.dev/`). Para que el juego sea usable en un celular, el wrapper inyecta un script de ~500 líneas (`patch.js`) **antes** de que cargue tu bundle. Ese script existe únicamente para esquivar unas cuantas cosas que el sitio hace en móvil:

| # | Qué tiene que hacer hoy `patch.js` | Por qué | Solución nativa propuesta (este documento) |
|---|---|---|---|
| 1 | Falsear `matchMedia('(pointer: coarse)')` → `false` | La puerta "Play on a PC" bloquea los celulares | Reemplazar el bloqueo duro por un aviso suave que se pueda cerrar (§4.1) |
| 2 | Reescribir ~16 reglas `@media (pointer: coarse)` en el CSSOM | El layout se elige por *tipo de puntero*, así que un celular recibe un layout apilado/al 100 % incluso con viewport ancho | Elegir el layout por *viewport* y usar `pointer: coarse` solo para ajustes táctiles (§4.2) |
| 3 | Forzar un viewport virtual de 1920 px con `<meta viewport>` | El zoom/cámara del mapa dependen del tamaño del viewport; con 1280 px la sala entera cabe y se ve diminuta | Exponer zoom del mapa y escala de la UI como ajustes reales, con un valor por defecto adaptado a móvil (§4.3) |
| 4 | Bloquear el zoom (`user-scalable=no`, escala mín/máx) | Los toques rápidos disparan el zoom por doble toque del navegador | `touch-action: manipulation` (solo CSS) (§4.4) |
| 5 | Limitar `devicePixelRatio` a 1.0 | Los canvas se dimensionan `cssPx × dpr`; con dpr 2.81 son ~7 canvas de 3748×1730 (~180 MB de texturas GPU) | Limitar la resolución de *render* en táctiles y añadir un ajuste de calidad (§4.6) |
| 6 | Quitar `mix-blend-mode` | Dos canvas con `plus-lighter` fuerzan composición intermedia costosa en GPUs móviles | Modo "efectos reducidos" en móvil (§4.7) |
| 7 | (Experimental) limitar `requestAnimationFrame` | Un celular no sostiene 60 fps; "30 estables" se siente mejor que "60 con bajones a 15" | Lógica con paso fijo + límite de fps opcional (§4.8) |
| 8 | *(capa nativa Kotlin)* mando en pantalla que inyecta eventos de teclado | No hay controles táctiles | Controles táctiles integrados en la web (§4.9) |
| 9 | *(nativo)* Margen para que los botones no queden bajo las esquinas curvas | No hay manejo de safe areas | `env(safe-area-inset-*)` (§4.5) |

Si se atienden estos puntos, **el script de parche del wrapper se puede eliminar** y el wrapper queda reducido a "un WebView que abre tu URL", o incluso desaparece a favor de una PWA instalable (§4.11).

---

## 2. Contexto y lo que observé

Esto es lo que medí en la página tal como la recibe el wrapper (HTML + CSS) y en el juego en ejecución. No tengo acceso a tu código fuente, así que trata los "por qué" como mi mejor inferencia y corrígeme donde me equivoque.

- **Puerta:** el juego consulta `matchMedia('(pointer: coarse)')` y muestra *"Play on a PC"*.
- **CSS:** la hoja de estilos contiene unas 16 reglas `@media (pointer: coarse)` (el banner pasa a una columna, `.chat { width: 100% }`, `html { position: fixed }`, clan/inventario a una columna, …). Aunque a la página se le dé un viewport de 1280 px, el motor CSS sigue evaluando el puntero táctil *real*, así que gana el layout "móvil".
- **Tamaños:** la UI usa `rem` con una variable CSS `--ui` fijada por JS (observé `0.7` tanto en desktop como en celular) y una variable `--dpr`. El canvas del lobby se dimensiona en `rem` según el viewport (p. ej. `114.286rem × 52.77rem` ≈ 1280×591 px CSS).
- **Memoria de canvas:** con el `devicePixelRatio` real del celular (2.8125) el juego crea unos **7 canvas de ~3748×1730**, dos de ellos con `mix-blend-mode: plus-lighter`. Es la causa principal de que los FPS se desplomen en gamas medias (GPUs tipo Mali).
- **Cámara / zoom:** con un viewport de 1280 px CSS la sala del lobby cabe completa y se ve pequeña; en una ventana de escritorio de ~1900 px el mapa se dibuja más grande y la cámara sigue al personaje. Cuando el wrapper presenta un **viewport virtual de 1920 px**, el celular reproduce exactamente el comportamiento de escritorio (mismas proporciones, misma cámara). Por eso parece que el zoom del mapa se deriva del tamaño del viewport.

Con `DESKTOP_WIDTH = 1920`, `MAX_DPR = 1.0`, blends eliminados y zoom bloqueado, el juego es totalmente jugable en un celular. Lo que queda por resolver es el **input táctil**, que hoy el wrapper cubre de forma nativa (§4.9).

---

## 3. Principios de diseño (para no afectar nunca al desktop)

1. **Condicionar todo a una única prueba estricta de "táctil principal"**, no a `any-pointer` (que es verdadero en laptops con pantalla táctil):

   ```js
   // true en celulares/tablets, false en desktops Y en laptops con pantalla táctil
   export const isTouchPrimary =
     matchMedia('(pointer: coarse)').matches && matchMedia('(hover: none)').matches;
   ```

2. **Permitir que el usuario lo cambie** con un ajuste: `Layout: Auto / Desktop / Móvil`. `Auto` usa `isTouchPrimary`. Esto cubre también tablets, Chromebooks y plegables.
3. **CSS aditivo siempre que se pueda:** bloques `@media (pointer: coarse) and (hover: none) { … }`, `touch-action`, `env()`; en desktop no hacen nada.
4. **Sin cambios en los valores por defecto del desktop.** Todo ajuste nuevo mantiene el comportamiento actual cuando `isTouchPrimary` es falso.

---

## 4. Propuestas en detalle

### 4.1 Reemplazar la puerta "Play on a PC"

**Hoy:** los celulares quedan bloqueados.
**Propuesta:** condicionar por *capacidad*, no por tipo de puntero.

- Mostrar un aviso que se pueda cerrar ("Se juega mejor con teclado — continuar de todos modos") en lugar de bloquear.
- Si se necesita un bloqueo real, basarlo en requisitos efectivos (soporte de WebGL/WASM, memoria disponible), no en `pointer: coarse`.
- Opcionalmente respetar `?mobile=1` o un ajuste guardado para que usuarios avanzados puedan forzarlo.

### 4.2 Elegir el layout por viewport, no por tipo de puntero

**Hoy:** `@media (pointer: coarse)` cambia el layout (banner en una columna, chat al 100 %, `position: fixed` en `html`, …) sin importar cuánto espacio haya.
**Propuesta:**

- Mover las decisiones de *layout* a breakpoints de ancho/alto (`@media (max-width: …)`), los mismos que ya usas para ventanas pequeñas.
- Dejar `pointer: coarse` **solo** para ajustes táctiles (áreas de toque más grandes, sin UI dependiente de hover).
- Ofrecer un layout compacto real para viewports muy pequeños, o apoyarse en §4.3 (layout de escritorio escalado) para que los celulares reciban simplemente el layout de escritorio.

### 4.3 Zoom del mapa y escala de la UI como ajustes explícitos

**Observación:** la cámara/zoom del lobby se comporta distinto con 1280 y con ~1900 px CSS de ancho, y el tamaño de la UI está ligado a `--ui` (0.7).
**Propuesta:**

- Añadir dos ajustes independientes: **Escala de UI** (controla `--ui`) y **Zoom del mapa**.
- En dispositivos táctiles, derivar el zoom por defecto de una *resolución virtual de escritorio* (p. ej. apuntar a un ancho lógico de ~1600–1920 px) en lugar de los px CSS reales, de modo que un celular se vea como una ventana de escritorio.
- Compatible con pixel art: mantener pasos de zoom enteros e `image-rendering: pixelated`.

Así ningún wrapper necesita falsear un viewport de 1920 px mediante `<meta name="viewport">`.

### 4.4 Evitar el zoom por doble toque (solo CSS)

**Hoy:** el wrapper congela la escala del viewport (`user-scalable=no`, `minimum-scale=maximum-scale`) porque los toques rápidos disparan el zoom por doble toque.
**Propuesta (preferida, accesible y sin tocar el meta):**

```css
html, body { touch-action: manipulation; overscroll-behavior: none; }
/* solo si el juego implementa sus propios gestos de arrastre sobre el canvas: */
canvas { touch-action: none; }
```

`touch-action` solo afecta al input táctil → **sin efecto en desktop**.

### 4.5 Safe areas (esquinas curvas / notch)

Los botones pegados al borde de la pantalla quedan escondidos bajo las esquinas curvas y los recortes.

```html
<meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover">
```

```css
.top-bar, .side-buttons {
  padding-left:  max(var(--pad, 8px), env(safe-area-inset-left));
  padding-right: max(var(--pad, 8px), env(safe-area-inset-right));
}
```

`env(safe-area-inset-*)` vale `0` en desktop → sin cambios.

### 4.6 Limitar la resolución de render en dispositivos táctiles

**Hoy:** los canvas se dimensionan `cssPx × devicePixelRatio` y `--dpr` se fija con el valor real.
**Propuesta:** introducir un tope de escala de render, aplicado solo en dispositivos con táctil principal:

```js
const MAX_RENDER_DPR = isTouchPrimary ? 1 : Infinity;   // desktop sin cambios
export const renderDpr = () => Math.min(window.devicePixelRatio || 1, MAX_RENDER_DPR);
```

- Usar `renderDpr()` donde se dimensionan los canvas y se fija `--dpr`; recalcular en `resize`/cambio de DPR.
- El arte es pixel art con `image-rendering: pixelated`, así que la pérdida visual con dpr 1.0 es pequeña.
- Añadir un ajuste de **Calidad gráfica** (Baja = 1.0, Media = 1.5, Alta = nativa) con valor por defecto Baja/Media en móvil.

Efecto medido en mis pruebas: 7.9× menos píxeles que con el dpr nativo en un Galaxy A16.

### 4.7 Modo "efectos reducidos" (blend modes)

Dos canvas usan `mix-blend-mode: plus-lighter`. En GPUs móviles basadas en tiles, cada blend distinto de `normal` obliga a crear una superficie intermedia.

- En dispositivos táctiles, usar por defecto **efectos reducidos**: `mix-blend-mode: normal` en esas capas.
- Mejor aún: dibujar el brillo aditivo *dentro* del canvas (`ctx.globalCompositeOperation = 'lighter'` o la función de blend de GL) en lugar de usar composición CSS; conserva el aspecto y elimina el costo.

### 4.8 Ritmo de fotogramas (frame pacing)

Un celular que no sostiene 60 fps se siente mejor a 30 estables.

- Desacoplar la lógica del juego de `requestAnimationFrame` con un **paso de tiempo fijo**, para que un render más lento no ralentice el juego:

  ```js
  const STEP = 1000 / 60;
  let acc = 0, last = performance.now();
  function frame(t) {
    acc += Math.min(t - last, 100); last = t;
    while (acc >= STEP) { update(STEP); acc -= STEP; }
    render();
    requestAnimationFrame(frame);
  }
  requestAnimationFrame(frame);
  ```

- Con eso, exponer un ajuste opcional de **Límite de FPS (30 / 60 / sin límite)**.
- Probé limitar `requestAnimationFrame` desde fuera como experimento, pero no es seguro justamente porque la lógica parece estar ligada al callback del frame; por eso tiene que hacerse dentro del juego.
- Un overlay de FPS/diagnóstico integrado (p. ej. `?debug`) facilitaría mucho el ajuste para todos.

### 4.9 Controles táctiles integrados (el punto grande)

Hoy no hay controles táctiles. El wrapper aporta un **mando en pantalla nativo que inyecta eventos de teclado reales**. Esta es la UX a la que llegué y que sugeriría implementar en la web (overlay HTML/CSS, visible solo con `isTouchPrimary` o cuando el usuario lo active):

**Activación**
- Un pequeño círculo blanco flotante (estilo "assistive touch"): se arrastra, se pega al borde más cercano, se atenúa cuando no se usa y recuerda su posición.
- **Doble toque** para abrir el mando; un pequeño botón **✕** abajo al centro lo cierra.

**Distribución (horizontal)**
- **Izquierda:** cruz de movimiento, más `Q`, la tecla de *esperar* y `Esc` (arriba a la izquierda).
- **Derecha:** `1`–`9` como teclado numérico 3×3, más un botón alto de **clic derecho**.
- Un pequeño switch **Clásico / Moderno** para coincidir con el esquema de controles del propio juego:

  | | Clásico | Moderno |
  |---|---|---|
  | Mover | `W` `A` `S` `D` | Flechas |
  | Esperar | `E` | `W` |

  (La pantalla de teclas del juego ya muestra este mapeo; los botones táctiles deberían seguir las teclas que el usuario tenga configuradas.)

**Ergonomía que importó en la práctica**
- Botones de ~50 dp con ~6 dp de separación; detección de toque con holgura de medio hueco para no perder toques entre botones.
- Semitransparentes en reposo, más brillantes al pulsar; vibración háptica (`navigator.vibrate(10)`).
- **Multitouch real:** cada dedo es independiente (moverse y usar una habilidad a la vez).
- **Deslizar entre direcciones** sin levantar el pulgar.
- **Auto-repetición** en las teclas de movimiento como un teclado físico (≈450 ms de retardo y luego ≈45 ms).
- Los toques **fuera** de los botones pasan al juego (la interacción con el mapa sigue funcionando).
- Respetar las safe areas (§4.5); soltar todas las teclas en `visibilitychange`/`blur` para que el personaje no siga caminando solo.
- Llamar directamente a tu manejador de input (no hace falta sintetizar `KeyboardEvent`).

### 4.10 Clic derecho y hover en táctil

El juego usa clic derecho (p. ej. duelo/acciones contextuales) y estado dependiente de hover (cambios de cursor como la clase de cursor "over-duel"). En táctil no existe ninguno de los dos.

- **Pulsación larga** (~400 ms) sobre un objetivo ⇒ equivale al clic derecho / `contextmenu`.
- Ofrecer además un botón de **clic derecho** en pantalla que actúe sobre el último objetivo seleccionado/tocado (es lo que hace hoy el wrapper).
- Actualizar el estado de hover/"objetivo del cursor" en `pointerdown`/`pointermove` cuando `pointerType === 'touch'`, ya que no hay hover.
- Preferir Pointer Events en lugar de eventos solo de ratón.

### 4.11 PWA, pantalla completa y orientación (vuelve opcional el wrapper)

- Añadir un **Web App Manifest** (`display: "fullscreen"`, `orientation: "landscape"`, iconos, `theme_color`) para que los jugadores puedan usar "Añadir a pantalla de inicio" sin wrapper.
- Botón opcional de **pantalla completa** (Fullscreen API) y `screen.orientation.lock('landscape')` una vez en pantalla completa.
- Si algún día se quiere presencia en Play Store, una **Trusted Web Activity** puede envolver la PWA con prácticamente cero código propio.
- Usar `100dvh`/`100svh` en lugar de `100vh` y evitar el hack `html { position: fixed }` para la barra del navegador móvil.

### 4.12 Selector de archivos de la ROM

En algunos WebViews de Android el atributo `accept=".nds,.zip,…"` no se respeta (`.nds` no es un tipo MIME válido) y el selector no deja elegir nada. Convendría aceptar también tipos genéricos (`application/octet-stream`, `application/zip`) u ofrecer un selector alternativo sin filtro `accept`.

---

## 5. Plan de despliegue sugerido

**Fase 0 — bajo riesgo, cambios pequeños (uno o dos días)**
- §4.4 `touch-action: manipulation`
- §4.5 padding de safe areas + `viewport-fit=cover`
- §4.1 puerta suave ("continuar de todos modos")

**Fase 1 — rendimiento y layout**
- §4.6 tope de DPR de render + ajuste de calidad
- §4.7 modo de efectos reducidos
- §4.2 layout por viewport / `Layout: Auto/Desktop/Móvil`
- §4.3 ajustes de Escala de UI y Zoom del mapa

**Fase 2 — UX táctil**
- §4.9 overlay de controles táctiles (+ Clásico/Moderno)
- §4.10 pulsación larga = clic derecho, hover amigable con táctil
- §4.8 paso de tiempo fijo + límite de fps

**Fase 3 — distribución**
- §4.11 manifest de PWA (y opcionalmente una TWA)

---

## 6. Checklist de aceptación

**Desktop — debe quedar idéntico a hoy**
- [ ] Sin diferencias visuales ni de layout en tamaños comunes (1280, 1440, 1920, 2560) con dpr 1, 1.25, 1.5 y 2.
- [ ] Las laptops con pantalla táctil (ratón + táctil) conservan la experiencia de escritorio.
- [ ] No aparece UI nueva a menos que el usuario la active.
- [ ] Rendimiento sin cambios (tiempo de frame, memoria).

**Móvil (celular en horizontal)**
- [ ] El juego carga sin el bloqueo "Play on a PC".
- [ ] El lobby se ve y se comporta como en desktop (mismo comportamiento de cámara/zoom).
- [ ] No hay zoom accidental del navegador al tocar rápido.
- [ ] Los botones del HUD no quedan ocultos por esquinas curvas/notch.
- [ ] FPS estables en un dispositivo de gama media (p. ej. tipo Galaxy A16).
- [ ] Todas las acciones se pueden hacer con el táctil: mover, esperar, Q, Esc, 1–9, clic derecho.
- [ ] Los toques sobre el mapa siguen funcionando con el mando visible.

---

## 7. Cómo puedo ayudar

- Puedo compartir mi `patch.js` completo, la implementación del mando nativo y las mediciones (tamaños de canvas, FPS antes/después) como referencia.
- Con gusto pruebo cualquier build/rama en un celular real y te reporto los resultados.
- Cuando estos puntos estén publicados, eliminaré la lógica de parche del wrapper y dirigiré a los usuarios a la experiencia nativa.

¡Gracias por el juego y por considerar esta propuesta!

---

### Apéndice — valores que usa hoy el wrapper

| Ajuste | Valor | Significado |
|---|---|---|
| Ancho del viewport virtual | `1920` | El celular se presenta como una ventana de 1920 px (cámara/zoom iguales a desktop) |
| `MAX_DPR` | `1.0` | Tope de escala de render en el celular (el nativo es 2.8125) |
| Blend modes | eliminados | `mix-blend-mode` forzado a `normal` |
| Zoom | bloqueado | `user-scalable=no`, escala mín = máx |
| Media queries de puntero | `coarse → none` | Fuerza la rama CSS de escritorio |
| Mando | nativo | Clásico: WASD + `E`; Moderno: flechas + `W`; más `Q`, `Esc`, `1`–`9`, clic derecho |
