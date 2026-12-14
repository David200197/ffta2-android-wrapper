// patch.js — inyectado por la app Android (PatchWebViewClient / document-start) en ffta2.dev
// ANTES de que cargue el bundle del juego. Sirve para:
//   1) Derribar la puerta "Play on a PC" (matchMedia pointer:coarse -> false).
//   2) Que el juego se vea EXACTAMENTE como en escritorio:
//        a) viewport virtual de 1280px escalado a la pantalla (LAYOUT='desktop')
//        b) CSS: se reescriben las @media (pointer:coarse) de las hojas de estilo
//           del juego (DESKTOP_CSS). OJO: el spoof de matchMedia solo engana a
//           JS; el motor CSS del WebView sigue viendo el puntero tactil real y
//           aplicaba el layout movil (banner apilado, chat al 100%, etc.)
//           aunque el viewport fuese de 1280px.
//   3) ZOOM bloqueado (user-scalable=no + escala congelada): el doble-toque
//      del juego estaba activando el zoom "solo".
//   4) Tope de devicePixelRatio (CONFIG.MAX_DPR, fix de FPS): el juego
//      dimensiona sus canvas como cssPx*dpr y con el dpr real del movil
//      (2.8125) crea 7 canvas de 3748x1730 (~180MB de texturas GPU, 2 con
//      blend plus-lighter) -> los FPS se desploman.
// Itera este archivo desde tu PC: edit -> dev.bat run.
//
// -----------------------------------------------------------------------------
// v4.2.0 — fix de bajones de FPS en gamas de entrada (p.ej. Galaxy A16):
//   - MAX_DPR 1.5 -> 1.0: 2.25x menos pixeles que con 1.5 (7.9x menos que el
//     dpr real 2.8125). Al ser pixel-art con image-rendering:pixelated la
//     perdida visual es minima; si el texto queda muy blando probar 1.25.
//   - STRIP_BLENDS (nuevo): neutraliza mix-blend-mode. Los 2 canvas con
//     plus-lighter fuerzan superficies intermedias de compositing en GPUs
//     moviles con tiles (Mali): de lo mas caro que puede pintar el chip.
//     Doble mecanismo: regla <style> canvas{...!important} (cubre styles
//     inline/JS) + reescritura CSSOM de las hojas (cubre wrappers/divs).
//   - Medidor de FPS: log "FPS: N" cada 5s (primer minuto) y luego cada 30s.
//     Historial numerico en window.__ffta2Patch.fps. Sirve para A/B de configs.
//   - Diagnostico de canvas: window.__ffta2Patch.canvasCheck() — ejecutarlo
//     EN PARTIDA desde la consola de chrome://inspect. Si los ratios
//     backing/CSS salen ~2.8, el tope dpr NO llego a los canvas (patch
//     inyectado tarde => el fix de FPS no se esta aplicando).
//   - FRAME_CAP (nuevo, experimental, OFF): tope de requestAnimationFrame
//     para dar "30 estables" en vez de 60 con bajones a 15. Ver comentarios.
//
// -----------------------------------------------------------------------------
// v4.3.0 — RENDER_SCALE: reduce SOLO el backing-store (canvas.width/height) de
//   los canvas anchos (>= RENDER_MIN_W), sin tocar el layout ni el viewport.
//   1920x886 -> 1280x591 con 2/3 (44% de los pixeles). Misma proporcion en ambos
//   ejes (no deforma). Guard anti-cascada (si el juego re-escribe el valor que
//   leyo, 1280 no se vuelve 853). Cubre setters width/height, setAttribute y
//   canvas nacidos por markup (barrido). Si el canvas encoge en pantalla por no
//   tener tamano CSS explicito, se le fija style width/height = tamano logico.
//   RENDER_SCALE = 1 -> apagado. (Reemplaza el enfoque de reducir el viewport a
//   1280, que descolocaba el layout fijo de 1920 del juego.)
//
// -----------------------------------------------------------------------------
// v4.4.0 — READ_FREQUENTLY_2D 'auto' (ingenieria inversa del bundle de
//   ffta2.dev, ver informe-READ_FREQUENTLY_2D.md):
//   - El juego crea ~80 canvas 2D. Los que se ven en pantalla (#view 2D,
//     #import-dust, backdrop animado) componen a 60fps: en GPU van fluidos.
//     El resto (sprites decodificados, mapa, zonas, rutas, efectos) son
//     OFFSCREEN: se dibujan una vez, se guardan en caches del juego y se leen
//     con getImageData (hit-tests, zonas, salidas). Con GPU acelerada cada uno
//     cuesta una textura GPU propia (doble residencia con su copia en atlas
//     WebGL) y cada lectura es un readback GPU->CPU con flush: por eso con
//     false "empieza muy bien y luego se pone lento con picos" (fuga de
//     memoria GPU medida: gfx 300->1300MB en combate, y keepUsedPictures()
//     solo libera atlas al TERMINAR la batalla).
//   - 'auto' (nuevo, recomendado): canvas 2D OFFSCREEN (sin parentNode al
//     hacer getContext) -> willReadFrequently:true (CPU: sin textura GPU, sin
//     readbacks; la cachas viven en RAM como con true). Canvas EN PANTALLA
//     (con parentNode: #view, dust, backdrop) -> GPU original (composicion
//     fluida como con false). Red de seguridad TWIN: si un canvas GPU recibe
//     getImageData, se sirve desde una copia CPU cacheada (se invalida sola
//     si el canvas vuelve a dibujarse o cambia width/height). Nunca peor
//     que un readback directo.
//   - true (4.3.2) y false (original) siguen disponibles para A/B.
//   - Telemetria: window.__ffta2Patch.readFreq = {cpu, gpu, reads, copies,
//     recopies}. copies/recopies altos = canvas que muta y se lee (candidato
//     a revision del modo).
//
// -----------------------------------------------------------------------------
// v4.5.0 — fix de los canvas que escapaban al tope MAX_DPR (delatados por el
//   canvasCheck en los logs: 19/26 canvas con ratio ~2.8125):
//   - CAUSA (ingenieria inversa, main-D1gRUvhc.js, fn Kc): el juego dimensiona
//     sus canvas VISIBLES con ResizeObserver {box:'device-pixel-content-box'}
//     usando entry.devicePixelContentBoxSize[0].inlineSize/blockSize como
//     backing-store. Esa API es NATIVA y devuelve PIXELES FISICOS del
//     dispositivo: NO pasa por window.devicePixelRatio, asi que el tope
//     MAX_DPR de la v4.2 no la afectaba y esos canvas quedaban a
//     cssPx*dprReal (7.9x pixeles de lo necesario = fill de GPU tirado).
//     No era "el parche llego tarde": el parche llega antes que el bundle;
//     el juego simplemente leia los pixeles fisicos por otra via.
//   - FIX: se redefine el getter de
//     ResizeObserverEntry.prototype.devicePixelContentBoxSize para escalar
//     el valor nativo por MAX_DPR/REAL_DPR (= lo que el juego calcularia en
//     un PC con dpr 1). Fallback: si el getter no esta en el prototipo, se
//     envuelve el callback en el constructor ResizeObserver y se redefine
//     la propiedad en cada entry. El fallback del propio juego
//     (contentRect*window.devicePixelRatio, ya capado) produce el mismo
//     valor, asi que ambas rutas quedan coherentes.
//   - Telemetria: window.__ffta2Patch.ro = {on, mode, scale, reads, entries}.
//     El diagnostico de canvas ahora confirma "N/N canvas al tope" cuando el
//     fix aplica.
//
// -----------------------------------------------------------------------------
// v4.6.0 — arrastrar para reordenar personajes con el DEDO (seleccion de
//   personajes / estrategia):
//   - CAUSA (main-D1gRUvhc.js, hook sortable Lu): el arrastre arranca a los
//     8px de movimiento en pointermove y termina en pointerup O pointercancel.
//     Con el dedo, sin touch-action:none, el navegador reclama el gesto como
//     scroll y dispara pointercancel -> el juego lo interpreta como "soltar".
//     El juego preve un modo tactil (opcion `hold` + preventDefault en
//     touchmove) pero ninguna lista lo activa, porque en movil nativo el
//     reordenado se desactiva (layout movil). Aqui forzamos layout de
//     escritorio, asi que el arrastre queda activo con puntero tactil.
//   - FIX (SORT_TOUCH_FIX): pulsacion larga (SORT_HOLD_MS) sobre una tarjeta
//     [data-sortable-place] arma el arrastre; el resto de gestos sigue siendo
//     scroll normal (sin touch-action:none). Se retiene el pointerdown tactil
//     y, tras la pulsacion larga, se reenvia al juego como pointerdown
//     sintetico (pointerType 'mouse', para que arme al instante). Mientras el
//     arrastre esta armado, un touchmove no pasivo hace preventDefault para
//     que el navegador no robe el gesto (sin pointercancel).
//   - La tolerancia de movimiento (SORT_SLOP_DIP) se da en pixeles FISICOS
//     (dip) y se convierte a px CSS segun la escala del viewport virtual.
//
// -----------------------------------------------------------------------------
// v4.7.0 — ZOOM (pellizco) y desplazamiento del mapa con el DEDO:
//   - CAUSA (layout-top, controlador de camara X_): el zoom usa Pointer Events
//     (mapa de punteros activos; con 2 dedos escala segun la distancia entre
//     ellos) y en PC la rueda (wheel). El pellizco termina cuando llega un
//     pointercancel. Es el mismo problema que el arrastre de personajes:
//     el canvas del mapa (clase .battle-view en combate, #view en el mapa
//     del mundo) NO tiene touch-action en el CSS de la app principal (la regla
//     "#view,#stage{touch-action:none}" vive en style-*.css, que solo se carga
//     en las rutas especiales). Sin touch-action:none el navegador reclama el
//     pellizco/desplazamiento como gesto nativo y cancela los punteros tras
//     unos pocos pixeles: el zoom sube/baja "un poquito" aunque los dedos
//     sigan en la pantalla.
//   - FIX (MAP_TOUCH_FIX): touch-action:none sobre esos canvas. A diferencia de
//     las tarjetas, aqui no hace falta pulsacion larga: el lienzo de juego no
//     debe hacer scroll nativo, y el juego ya distingue toque / arrastre
//     (umbral de 8px) / pellizco. El zoom nativo del WebView sigue apagado
//     (setSupportZoom(false) + LOCK_ZOOM): solo actua el zoom del propio juego.
//
// -----------------------------------------------------------------------------
// v4.7.1 — arrastrar personajes ENTRE "Active" y "Reserve" con el dedo:
//   - SINTOMA: dentro de cada seccion el arrastre funcionaba, pero al cruzar de
//     Reserve a Active (o al reves) el personaje "se soltaba" y volvia a su sitio.
//   - CAUSA (main-D1gRUvhc.js, componente del roster `ig` + hook Lu): las dos
//     secciones se pintan con componentes distintos (tarjeta <button
//     .roster-card> arriba, <span .roster-tile> abajo) y cada una es un array
//     de hijos distinto. Al cruzar, Preact DESMONTA el elemento donde empezo
//     el toque y monta otro nuevo en la otra seccion. En Chromium los eventos
//     `touchmove` de un gesto tactil siguen yendo al elemento ORIGINAL aunque
//     ya este fuera del DOM, y desde un nodo desconectado NO llegan a
//     document/window. Nuestro touchmove de v4.6 (document, captura) quedaba
//     sordo -> sin preventDefault -> el navegador reclama el gesto como scroll
//     -> pointercancel -> el juego lo trata como "soltar sin cambios".
//     Con raton en PC no pasa porque los listeners del juego estan en window y
//     no dependen del elemento de origen.
//   - FIX 1: el bloqueo de scroll tambien se registra (no pasivo) en el propio
//     elemento tactil y en su tarjeta; esos nodos siguen recibiendo el touchmove
//     aunque queden desconectados.
//   - FIX 2 (red de seguridad): si aun asi llega un pointercancel con el
//     arrastre armado y ya en movimiento, se convierte en un pointerup sintetico
//     en el ultimo punto -> el personaje se SUELTA donde esta el dedo (se aplica
//     el cambio) en vez de revertirse.
//   - Telemetria: __ffta2Patch.sortTouch.rescued (cancelaciones convertidas).
//
// Los logs se ven en:
//   - chrome://inspect  (con el movil por USB, WebView debugging activo)
//   - adb logcat -s chromium:I   (o "dev.bat logs-all chromium")

(() => {
  'use strict';

  const VERSION = '4.7.1';

  // Idempotente: si ya corrio en este documento (document-start + red de
  // seguridad + fallback HTML), no se ejecuta dos veces.
  if (window.__ffta2Patch) return;
  window.__ffta2Patch = { v: VERSION, at: Date.now() };

  // ===== LOG ================================================================
  const PREFIX = '%c[ffta2-wrapper]';
  const STYLE = 'color:#3fa9ff;font-weight:bold';
  const log = (...a) => console.log(PREFIX, STYLE, ...a);
  const warn = (...a) => console.warn(PREFIX, STYLE, ...a);

  log('=== patch.js INICIADO ===');
  log('VERSION:', VERSION);
  log('URL:', location.href);
  log('UA :', navigator.userAgent);
  log('device:', (window.screen && (screen.width + 'x' + screen.height)) || 'N/A');

  // ===== DOM-ready helpers (document-start) ================================
  // Con addDocumentStartJavaScript el script corre ANTES de que exista <html>:
  // document.documentElement / document.head pueden ser null. Este helper
  // espera a que el parser cree el nodo raiz y entonces ejecuta fn.
  function whenRoot(fn) {
    if (document.documentElement) { fn(document.documentElement); return; }
    const o = new MutationObserver(() => {
      if (document.documentElement) { o.disconnect(); fn(document.documentElement); }
    });
    o.observe(document, { childList: true });
  }

  // ===== CONFIG =============================================================
  const CONFIG = {
    // 'desktop' -> monitor virtual de DESKTOP_WIDTH px escalado a la pantalla
    //              (por defecto). Con DESKTOP_CSS=true el juego se ve igual que
    //              en un PC.
    // 'mobile'  -> viewport device-width a escala 1:1; el juego monta su
    //              layout movil/tablet nativo (ancho real = banda 48-79.98rem).
    LAYOUT: 'desktop',
    // Ancho del "monitor" simulado en px CSS. 1280 = justo por encima del
    // breakpoint desktop del juego (80rem). Mas pequeno (p.ej. 1100/1024) =
    // UI mas grande en pantalla, pero cuidado con bajar de ~1000px.
    DESKTOP_WIDTH: 1920,   // solo con LAYOUT='desktop'
    // Reescribe las @media (pointer:coarse) del CSS del juego para que el
    // motor CSS tambien vea un puntero "no tactil". Sin esto, aunque el
    // viewport sea de 1280px, el CSS aplica el layout movil. Se ignora con
    // LAYOUT='mobile' (ahi si quieres el CSS tactil nativo).
    DESKTOP_CSS: true,
    // Ademas activa los estilos :hover de escritorio (@media (hover:hover) and
    // (pointer:fine)). En tactil el :hover se queda "pegado" tras un toque, asi
    // que va desactivado por defecto. No afecta al layout.
    HOVER_STYLES: false,
    // Congela la escala (minimum=maximum) y user-scalable=no. Sin esto el
    // doble-toque (constante en un juego de toques rapidos) dispara el zoom
    // del WebView y la vista queda "distorsionada"/desplazada. Ponlo en false
    // solo si quieres poder pellizcar.
    LOCK_ZOOM: true,
    // Tope de devicePixelRatio que ve el juego (FIX de FPS). El juego usa dpr
    // para dimensionar el backing-store de sus canvas y su var CSS --dpr.
    // Con el dpr real 2.8125 renderiza ~8x mas pixeles que en un PC (dpr 1).
    // v4.2: bajado a 1.0 = 2.25x menos pixeles que 1.5 y 7.9x menos que el
    // dpr real. Pixel-art + image-rendering:pixelated => perdida minima; si
    // el texto/HUD se ve muy blando prueba 1.25 (punto intermedio). Valores
    // previos: 1.5 (v4.1), 0 = sin tope (comportamiento original).
    MAX_DPR: 1.0,
    // FIX de GPU (v4.2): neutraliza mix-blend-mode. Cada canvas/elemento con
    // blend no-normal (los 2 plus-lighter del juego) obliga al compositor a
    // superficies intermedias: carisimo en GPUs moviles (Mali del A16).
    // Se hace por dos vias: <style> canvas{mix-blend-mode:normal!important}
    // (gana a styles inline/JS) y reescritura CSSOM de las hojas (gana a
    // selectores del juego sobre wrappers). Pierdes el efecto visual (glow
    // aditivo), ganas FPS de compositing. false = blends originales.
    STRIP_BLENDS: true,
    // EXPERIMENTAL (v4.2), OFF por defecto. 30 = limita requestAnimationFrame
    // a ~30fps: en un movil que no sostiene 60, "30 estables" se siente mejor
    // que 60 con bajones a 15 (y da el doble de presupuesto por frame al
    // emulador y al compositor). PELIGRO: si el juego liga su logica interna
    // a rAF (1 paso de simulacion por frame), correra a media velocidad.
    // Probar con cuidado y volver a 0 si el juego va "a camara lenta".
    // 0 = sin limite.
    FRAME_CAP: 0,
    // FIX de memoria/GPU (v4.3): factor del backing-store de los canvas anchos.
    // 2/3 => 1920x886 pasa a 1280x591. No cambia el layout (solo canvas.width/
    // height). 1 = apagado. Si ves el juego borroso, prueba 0.75; si el HUD
    // sale recortado/desplazado, ponlo en 1 (el juego usa su propio viewport GL).
    // DESACTIVADO (4.3.1): con 2/3 el mapa se agranda mucho y el juego es injugable.
    // El juego usa canvas.width/height para su propia escala/camara.
    RENDER_SCALE: 1,
    // (v4.4) Como tratar willReadFrequently en los contextos 2D del juego:
    //   'auto' (RECOMENDADO): canvas 2D offscreen (decodificados de ROM,
    //          zonas, rutas, efectos: los que el juego LEE con getImageData y
    //          acumula en caches) -> willReadFrequently:true (CPU). Sus bytes
    //          van a RAM (gfx se queda plano, como con true) y sus lecturas
    //          son memcpy (sin readbacks GPU->CPU). Los canvas EN PANTALLA
    //          (el #view 2D "flat", #import-dust, backdrop: animados a
    //          60fps) se quedan acelerados por GPU: composicion fluida igual
    //          que con false. Red de seguridad: si aun asi un canvas GPU
    //          recibe getImageData, se sirve desde una copia CPU cacheada
    //          ("twin") que se invalida sola cuando el canvas vuelve a
    //          dibujarse o cambia width/height. Telemetria en
    //          window.__ffta2Patch.readFreq.
    //   true  (v4.3.2): TODOS a CPU. Estable, pero la composicion del #view y
    //          el upload del frame corren en CPU -> pierde fluididez.
    //   false : sin tocar (GPU en todo). Mas fluido al principio; con el
    //          tiempo: readbacks con flush (picos) y residencia GPU doble de
    //          las caches de canvas (fuga gfx medida en combate).
    READ_FREQUENTLY_2D: 'auto',
    // Solo se escalan canvas cuyo ancho logico sea >= este valor (los pequenos
    // -minimapa, iconos- se dejan intactos).
    RENDER_MIN_W: 1000,
    // v4.6: arrastrar para reordenar personajes con el dedo (ver changelog).
    //   SORT_TOUCH_FIX : true = activo (pulsacion larga arma el arrastre).
    //   SORT_HOLD_MS   : ms de pulsacion larga. 250-400 razonable; <200 se
    //                    confunde con el scroll.
    //   SORT_SLOP_DIP  : tolerancia de movimiento (en pixeles fisicos/dip)
    //                    durante la pulsacion; si el dedo se mueve mas, se
    //                    considera scroll y no se arma el arrastre.
    SORT_TOUCH_FIX: true,
    SORT_HOLD_MS: 350,
    SORT_SLOP_DIP: 10,
    // v4.7: pellizco (zoom) y desplazamiento del mapa con el dedo.
    //   true = touch-action:none en los canvas del mapa (ver changelog).
    MAP_TOUCH_FIX: true,
  };

  // ===== 0) devicePixelRatio con tope (FIX de FPS) ==========================
  // Corre ANTES del bundle (la inyeccion en <head> lo garantiza): el juego lee
  // window.devicePixelRatio al dimensionar canvas y al fijar su var CSS --dpr.
  const REAL_DPR = window.devicePixelRatio || 1;
  if (CONFIG.MAX_DPR > 0 && REAL_DPR > CONFIG.MAX_DPR) {
    try {
      Object.defineProperty(window, 'devicePixelRatio', {
        get: () => CONFIG.MAX_DPR,
        configurable: true,
      });
      log('devicePixelRatio:', REAL_DPR, '->', CONFIG.MAX_DPR, '(tope FPS)');
    } catch (e) {
      warn('ERROR parcheando devicePixelRatio:', e);
    }
  } else {
    log('devicePixelRatio:', REAL_DPR, '(sin tope)');
  }

  // ===== 0a) ResizeObserver: devicePixelContentBoxSize (v4.5) ================
  // El juego dimensiona sus canvas visibles con ResizeObserver
  // {box:'device-pixel-content-box'} leyendo devicePixelContentBoxSize[0]
  // (píxeles FISICOS nativos). El tope MAX_DPR no llega a esa API, asi que
  // aqui se escala el valor por MAX_DPR/REAL_DPR: el juego recibe lo mismo
  // que recibiria en un PC (dpr 1) y su propio fallback
  // (contentRect*window.devicePixelRatio capado) da valores identicos.
  const ROE = { on: false, mode: 'off', scale: 1, reads: 0, entries: 0 };
  (function patchDevicePixelContentBox() {
    if (!(CONFIG.MAX_DPR > 0) || !(REAL_DPR > CONFIG.MAX_DPR)) {
      ROE.mode = 'no-op (dpr real <= tope)';
      return;
    }
    const scale = CONFIG.MAX_DPR / REAL_DPR;
    ROE.scale = scale;
    const scaledArray = (a) => [{
      inlineSize: Math.max(0, Math.round(a[0].inlineSize * scale)),
      blockSize:  Math.max(0, Math.round(a[0].blockSize * scale)),
    }];
    // Via 1 (preferida): getter del prototipo -> cubre cualquier observer.
    try {
      const proto = window.ResizeObserverEntry && ResizeObserverEntry.prototype;
      const d = proto && Object.getOwnPropertyDescriptor(proto, 'devicePixelContentBoxSize');
      if (d && d.get) {
        const nativeGet = d.get;
        const counted = new WeakSet();
        Object.defineProperty(proto, 'devicePixelContentBoxSize', {
          get() {
            ROE.reads++;
            const a = nativeGet.call(this);
            if (!a || !a[0]) return a;   // vacio: no observado con esa box
            if (!counted.has(this)) { counted.add(this); ROE.entries++; }
            return scaledArray(a);
          },
          configurable: true, enumerable: true,
        });
        ROE.on = true; ROE.mode = 'prototype';
        log('ResizeObserver: devicePixelContentBoxSize escalado x' + scale.toFixed(4) +
            ' (fix canvas ratio ~' + REAL_DPR + ' -> ' + CONFIG.MAX_DPR + ')');
        return;
      }
    } catch (e) {
      warn('ResizeObserver: via prototipo fallo, probando constructor:', e);
    }
    // Via 2 (fallback): envolver el callback del constructor y redefinir la
    // propiedad como own-property en cada entry entregado.
    try {
      const NativeRO = window.ResizeObserver;
      if (!NativeRO) { ROE.mode = 'sin ResizeObserver'; return; }
      function PatchedRO(callback) {
        const wrapped = (entries, obs) => {
          try {
            for (const en of entries) {
              const a = en && en.devicePixelContentBoxSize;
              if (a && a[0]) {
                ROE.entries++;
                try {
                  Object.defineProperty(en, 'devicePixelContentBoxSize', {
                    value: scaledArray(a), configurable: true, enumerable: true,
                  });
                } catch (e2) { /* entry sellado: valor original */ }
              }
            }
          } catch (e3) { /* nunca romper la entrega de entradas */ }
          return callback(entries, obs);
        };
        return new NativeRO(wrapped);
      }
      PatchedRO.prototype = NativeRO.prototype;
      Object.defineProperty(window, 'ResizeObserver', {
        value: PatchedRO, writable: true, configurable: true,
      });
      ROE.on = true; ROE.mode = 'constructor';
      log('ResizeObserver: callbacks envueltos (fallback) x' + scale.toFixed(4));
    } catch (e) {
      warn('ERROR parcheando ResizeObserver:', e);
    }
  })();
  window.__ffta2Patch.ro = ROE;

  // ===== 0b) Tope de fps experimental =======================================
  // Solo si CONFIG.FRAME_CAP > 0. Corre antes que el bundle: envolvemos rAF
  // para que los callbacks se disparen como mucho cada 1000/FRAME_CAP ms.
  // Los frames "sobrantes" se re-agendan (no se pierden callbacks).
  if (CONFIG.FRAME_CAP > 0 && window.requestAnimationFrame) {
    const minDt = 1000 / CONFIG.FRAME_CAP - 1; // -1ms de tolerancia
    const origRAF = window.requestAnimationFrame.bind(window);
    let lastFrame = -1e9;
    window.requestAnimationFrame = function (cb) {
      return origRAF(function (t) {
        if (t - lastFrame >= minDt) { lastFrame = t; cb(t); }
        else { window.requestAnimationFrame(cb); } // aun no toca: re-agendar
      });
    };
    log('requestAnimationFrame: limitado a ~' + CONFIG.FRAME_CAP + ' fps (experimental)');
  }


  // ===== 0c) RENDER_SCALE: backing-store reducido (v4.3) ====================
  // Se instala ANTES del bundle. Intercepta width/height de HTMLCanvasElement.
  // Estado por canvas: lw/lh = valor "logico" que pidio el juego; los reales
  // (nativos) son round(l * RENDER_SCALE) si el canvas es ancho.
  const RS = { on: false, scaled: 0, skipped: 0, cssFixed: 0, sweeps: 0 };
  if (CONFIG.RENDER_SCALE > 0 && CONFIG.RENDER_SCALE < 1 && window.HTMLCanvasElement) {
    try {
      const S = CONFIG.RENDER_SCALE;
      const proto = HTMLCanvasElement.prototype;
      const dW = Object.getOwnPropertyDescriptor(proto, 'width');
      const dH = Object.getOwnPropertyDescriptor(proto, 'height');
      const st = new WeakMap();
      const origRAF0 = window.requestAnimationFrame.bind(window);
      const toInt = (v) => { v = Number(v); return Number.isFinite(v) && v >= 0 ? Math.floor(v) : 0; };

      const stateOf = (c) => {
        let s = st.get(c);
        if (!s) { s = { lw: null, lh: null, rw: -1, rh: -1, wide: false, chk: false }; st.set(c, s); }
        return s;
      };

      // Tras fijar tamanos: si el canvas no tiene tamano CSS propio, al
      // reducir el backing-store se encogeria en pantalla. Se comprueba una vez.
      function checkCss(c, s) {
        if (s.chk) return;
        s.chk = true;
        origRAF0(() => {
          try {
            if (!c.isConnected || !s.wide) return;
            const r = c.getBoundingClientRect();
            const w = c.style.width, h = c.style.height;
            if (!w && r.width && Math.abs(r.width - s.rw) < 2 && r.width < s.lw * 0.9) {
              c.style.width = s.lw + 'px';
              c.style.height = s.lh + 'px';
              RS.cssFixed++;
              log('RENDER_SCALE: canvas sin tamano CSS -> style fijado a ' + s.lw + 'x' + s.lh);
            }
          } catch (e) { /* ignorar */ }
        });
      }

      // Aplica los tamanos reales a partir de los logicos del juego.
      function apply(c, s) {
        const wide = s.lw !== null && s.lw >= CONFIG.RENDER_MIN_W;
        const rw = s.lw === null ? null : (wide ? Math.max(1, Math.round(s.lw * S)) : s.lw);
        const rh = s.lh === null ? null : (wide ? Math.max(1, Math.round(s.lh * S)) : s.lh);
        if (wide && !s.wide) { RS.scaled++; log('RENDER_SCALE: canvas ' + s.lw + 'x' + s.lh + ' -> ' + rw + 'x' + rh); }
        s.wide = wide;
        if (rw !== null && rw !== s.rw) { s.rw = rw; dW.set.call(c, rw); }
        if (rh !== null && rh !== s.rh) { s.rh = rh; dH.set.call(c, rh); }
        if (wide) checkCss(c, s);
      }

      // Guard anti-cascada: si el valor entrante es el real que ya pusimos
      // (el juego lo leyo y lo reescribe), se acepta tal cual como "logico
      // ya escalado" y NO se vuelve a multiplicar.
      function setW(c, v) {
        const s = stateOf(c); v = toInt(v);
        if (s.wide && v === s.rw) { dW.set.call(c, v); return; }
        s.lw = v; apply(c, s);
        if (!s.wide) { s.rw = v; dW.set.call(c, v); }
      }
      function setH(c, v) {
        const s = stateOf(c); v = toInt(v);
        if (s.wide && v === s.rh) { dH.set.call(c, v); return; }
        s.lh = v; apply(c, s);
        if (!s.wide) { s.rh = v; dH.set.call(c, v); }
      }

      Object.defineProperty(proto, 'width', {
        get() { return dW.get.call(this); },
        set(v) { setW(this, v); },
        configurable: true, enumerable: true,
      });
      Object.defineProperty(proto, 'height', {
        get() { return dH.get.call(this); },
        set(v) { setH(this, v); },
        configurable: true, enumerable: true,
      });

      // setAttribute('width'|'height') sobre canvas
      const origSetAttr = Element.prototype.setAttribute;
      Element.prototype.setAttribute = function (name, value) {
        if (this instanceof HTMLCanvasElement && typeof name === 'string') {
          const n = name.toLowerCase();
          if (n === 'width') { setW(this, parseInt(value, 10)); return; }
          if (n === 'height') { setH(this, parseInt(value, 10)); return; }
        }
        return origSetAttr.call(this, name, value);
      };

      // Barrido: canvas nacidos por markup (width/height en el HTML)
      function sweep() {
        RS.sweeps++;
        const cs = document.querySelectorAll('canvas');
        for (let i = 0; i < cs.length; i++) {
          const c = cs[i];
          if (st.has(c)) continue;
          const w = dW.get.call(c), h = dH.get.call(c);
          if (w >= CONFIG.RENDER_MIN_W) { const s = stateOf(c); s.lw = w; s.lh = h; apply(c, s); }
          else RS.skipped++;
        }
      }
      document.addEventListener('DOMContentLoaded', sweep);
      window.addEventListener('load', sweep);
      [500, 2000, 6000].forEach((ms) => setTimeout(sweep, ms));

      RS.on = true;
      window.__ffta2Patch.renderScale = RS;
      log('RENDER_SCALE: backing-store de canvas >= ' + CONFIG.RENDER_MIN_W + 'px a x' + S.toFixed(3));
    } catch (e) {
      warn('ERROR instalando RENDER_SCALE:', e);
    }
  }

  // ===== 0d) READ_FREQUENTLY_2D (v4.4: 'auto' | true | false) ===============
  // Ingenieria inversa del bundle (ver informe-READ_FREQUENTLY_2D.md):
  //  - ~80 getContext('2d') en el juego; SOLO 2 pasan willReadFrequently:true
  //    por si mismos (el parser de color 1x1 y el medidor de texto).
  //  - Los canvas ANIMADOS EN PANTALLA (el #view 2D "flat" que compone
  //    zonas/fades/fx/textos cada frame entre los 6 canvas WebGL; el
  //    #import-dust; el backdrop animado) SIEMPRE tienen parentNode al hacer
  //    getContext (vienen del HTML o se montan en el DOM justo antes).
  //  - Los canvas de CACHE (sprites decodificados de la ROM, mapa, zonas,
  //    rutas, retratos, texturas de efectos, scratch/edge de los hechizos)
  //    NUNCA tienen parentNode: nacen con createElement, se rellenan una vez
  //    y viven en Maps del juego; algunos se leen con getImageData (hit-tests
  //    de flechas de orientacion, zonas, salidas, hojas de sprites).
  //  - El cache de atlas WebGL (Ec) solo borra texturas en el release del
  //    stage (fin de batalla): durante el combate cada sprite nuevo suma
  //    w*h*4 en textura GL + w*h*4 de textura de canvas 2D si va acelerado.
  // Modos:
  //  false  -> no tocar (GPU total: fluido al inicio, degrada + picos).
  //  true   -> todo a CPU (estable, menos fluido).
  //  'auto' -> offscreen (sin parentNode) a CPU; en pantalla (con parentNode)
  //            a GPU; + "twin" para lecturas sobre canvas GPU.
  const RF_MODE = CONFIG.READ_FREQUENTLY_2D;
  const RF = { mode: String(RF_MODE), cpu: 0, gpu: 0, reads: 0, copies: 0, recopies: 0 };
  if (RF_MODE !== false && window.HTMLCanvasElement && window.CanvasRenderingContext2D) {
    try {
      const gc2 = HTMLCanvasElement.prototype.getContext;
      const seen2d = new WeakSet();   // canvas ya clasificados (getContext se repite por frame)
      const twinOf = new WeakMap();   // ctx 2D GPU -> estado del twin
      const twinByCanvas = new WeakMap(); // canvas GPU -> estado del twin (para width/height)
      // Operaciones que "sucian" un canvas: si ocurren tras copiar el twin,
      // la proxima lectura re-copia. Si alguna no se puede envolver, el twin
      // para ese contexto se desactiva (lectura directa: correcta aunque lenta).
      const DIRTY_OPS = ['putImageData', 'drawImage', 'clearRect', 'fillRect',
                         'strokeRect', 'fill', 'stroke', 'fillText', 'strokeText'];

      // Copia CPU de un canvas GPU (se hace pocas veces: 1 por canvas estatico).
      function makeTwin(st) {
        const c = st.canvas;
        const twin = document.createElement('canvas');
        twin.width = c.width; twin.height = c.height;
        const tctx = twin.getContext('2d', { willReadFrequently: true });
        tctx.drawImage(c, 0, 0);          // un unico readback implicito, amortizado
        st.twin = twin; st.tctx = tctx;
        st.copies++; RF.copies++;
        if (st.copies > 1) RF.recopies++;
        if (st.copies === 6 || (st.copies > 6 && st.copies % 25 === 0)) {
          warn('READ_FREQUENTLY_2D: canvas ' + c.width + 'x' + c.height +
               ' copiado ' + st.copies + ' veces (muta y se lee): revisar modo');
        }
      }

      HTMLCanvasElement.prototype.getContext = function (type, attrs) {
        if (type !== '2d' || seen2d.has(this)) return gc2.apply(this, arguments);
        seen2d.add(this);
        attrs = (attrs && typeof attrs === 'object') ? Object.assign({}, attrs) : {};
        let cpu;
        if (attrs.willReadFrequently !== undefined) {
          cpu = !!attrs.willReadFrequently;   // decision explicita del juego: respetarla
        } else if (RF_MODE === true) {
          cpu = true;
        } else {
          cpu = !this.parentElement;          // 'auto': offscreen -> CPU, en DOM -> GPU
          attrs.willReadFrequently = cpu;
        }
        cpu ? RF.cpu++ : RF.gpu++;
        const ctx = gc2.call(this, type, attrs);
        // 'auto' + GPU: registrar twin por si el juego lee este canvas.
        if (ctx && !cpu && RF_MODE === 'auto') {
          const st = { canvas: this, twin: null, tctx: null, copies: 0, dead: false };
          twinOf.set(ctx, st);
          twinByCanvas.set(this, st);
          for (const m of DIRTY_OPS) {
            try {
              const orig = ctx[m];
              Object.defineProperty(ctx, m, {
                value: function (...a) { st.twin = null; return orig.apply(this, a); },
                writable: true, configurable: true, enumerable: false,
              });
            } catch (e) {
              st.dead = true;               // sin envoltura no podemos invalidar:
              twinOf.delete(ctx);           // lecturas directas (correctas)
              break;
            }
          }
        }
        return ctx;
      };

      // Lecturas: en 'auto', un ctx GPU se sirve desde su copia CPU (twin).
      const dGID = Object.getOwnPropertyDescriptor(CanvasRenderingContext2D.prototype, 'getImageData');
      CanvasRenderingContext2D.prototype.getImageData = function (x, y, w, h) {
        const st = (RF_MODE === 'auto') ? twinOf.get(this) : null;
        if (!st) return dGID.value.call(this, x, y, w, h);  // ctx CPU o del juego
        RF.reads++;
        const c = st.canvas;
        if (!st.twin || st.twin.width !== c.width || st.twin.height !== c.height) makeTwin(st);
        return dGID.value.call(st.tctx, x, y, w, h);
      };

      // Reset por width/height: asignar canvas.width (AUN CON EL MISMO VALOR)
      // borra el bitmap SIN pasar por ninguna op de dibujo => el twin quedaria
      // obsoleto. Se invalida aqui, encadenando sobre el descriptor vigente
      // (nativo, o del RENDER_SCALE si algun dia se activa: 0c corre antes y
      // este wrap captura SU setter). Nota: con RENDER_SCALE activo, un
      // canvas.setAttribute('width') no pasa por aqui (raro en el juego: los
      // canvas de markup son estaticos).
      if (RF_MODE === 'auto') {
        try {
          const dW2 = Object.getOwnPropertyDescriptor(HTMLCanvasElement.prototype, 'width');
          const dH2 = Object.getOwnPropertyDescriptor(HTMLCanvasElement.prototype, 'height');
          if (dW2 && dW2.get && dW2.set && dH2 && dH2.get && dH2.set) {
            Object.defineProperty(HTMLCanvasElement.prototype, 'width', {
              get() { return dW2.get.call(this); },
              set(v) {
                const s = twinByCanvas.get(this);
                if (s) s.twin = null;
                return dW2.set.call(this, v);
              },
              configurable: true, enumerable: true,
            });
            Object.defineProperty(HTMLCanvasElement.prototype, 'height', {
              get() { return dH2.get.call(this); },
              set(v) {
                const s = twinByCanvas.get(this);
                if (s) s.twin = null;
                return dH2.set.call(this, v);
              },
              configurable: true, enumerable: true,
            });
          } else {
            warn('READ_FREQUENTLY_2D: sin descriptores width/height; twin solo se invalida por ops de dibujo');
          }
        } catch (e) {
          warn('ERROR envolviendo width/height (invalidacion de twin):', e);
        }
      }

      window.__ffta2Patch.readFreq = RF;
      log('READ_FREQUENTLY_2D: modo ' + RF.mode +
          (RF_MODE === 'auto' ? ' (offscreen->CPU, en pantalla->GPU + twin de lecturas)'
           : RF_MODE === true ? ' (todos los 2D a CPU)' : ''));
    } catch (e) {
      warn('ERROR instalando READ_FREQUENTLY_2D:', e);
    }
  }

  // ===== 1) Parche de matchMedia (puerta + UX escritorio) ===================
  const realMatchMedia = window.matchMedia.bind(window);
  const reCoarse = /\(\s*pointer\s*:\s*coarse\s*\)/i;
  const reFine = /\(\s*pointer\s*:\s*fine\s*\)/i;
  let mmCalls = 0;
  // Cache de MQL parcheados: si el juego consulta la misma query en cada
  // frame (puerta, UI), evitamos fabricar un MediaQueryList nuevo por llamada.
  const patchedMqls = new Map();

  window.matchMedia = function (query) {
    mmCalls++;
    const mql = realMatchMedia(query);
    if (reCoarse.test(query) || reFine.test(query)) {
      const cached = patchedMqls.get(query);
      if (cached) return cached;
      const wantFine = reFine.test(query);
      try {
        Object.defineProperty(mql, 'matches', {
          get: () => wantFine,
          configurable: true,
        });
        mql.addEventListener = function (type, listener, options) {
          if (type === 'change') return;
          return MediaQueryList.prototype.addEventListener.call(this, type, listener, options);
        };
        mql.onchange = null;
      } catch (e) {
        warn('ERROR parcheando matchMedia para:', query, e);
      }
      patchedMqls.set(query, mql);
    }
    return mql;
  };
  log('matchMedia() parcheado');

  // Verificacion inmediata: si el override funciona, estos valores son fijos.
  try {
    const coarse = window.matchMedia('(pointer: coarse)').matches;
    const fine = window.matchMedia('(pointer: fine)').matches;
    log('verificacion -> pointer:coarse =', coarse, '(esperado false)');
    log('verificacion -> pointer:fine   =', fine, '(esperado true)');
    if (coarse !== false || fine !== true) {
      warn('!!! el override de matchMedia NO esta funcionando');
    }
  } catch (e) {
    warn('ERROR verificando matchMedia:', e);
  }


  // ===== 1b) CSS: neutralizar @media (pointer:coarse) =======================
  // El spoof de matchMedia() solo afecta a JS. El CSS del juego tiene ~16
  // reglas `@media (pointer:coarse)` (banner en 1 columna, .chat{width:100%},
  // html{position:fixed}, clan/inventario a 1 columna...) que el motor evalua
  // por su cuenta con el puntero tactil real. Las reescribimos en el CSSOM:
  //   (pointer:coarse) -> (pointer:none)   => falso en el telefono
  //   not (pointer:coarse) pasa a ser verdadero, igual que en un PC.
  const CSS_FIX = { sheets: 0, rules: 0, scans: 0, ms: 0, blends: 0 };
  const cssActive = CONFIG.DESKTOP_CSS && CONFIG.LAYOUT === 'desktop';
  const ANY_TRUE = '(min-width: 0px)'; // siempre verdadero, en cualquier dispositivo

  const reFeature = /\(\s*(pointer|hover)\s*:\s*(coarse|fine|hover|none)\s*\)/gi;
  function mapQuery(mt) {
    return mt.replace(reFeature, (m, feat, val) => {
      feat = feat.toLowerCase(); val = val.toLowerCase();
      if (feat === 'pointer' && val === 'coarse') return '(pointer: none)';
      if (CONFIG.HOVER_STYLES) {
        if (feat === 'pointer' && val === 'fine') return ANY_TRUE;
        if (feat === 'hover' && val === 'hover') return ANY_TRUE;
      }
      return m;
    });
  }

  const reCoarseLeft = /\(\s*pointer\s*:\s*coarse\s*\)/i;
  const sheetSeen = new WeakMap(); // hoja -> nº de reglas ya revisadas
  function fixRuleList(list) {
    for (let i = 0; i < list.length; i++) {
      const rule = list[i];
      // CSSMediaRule y CSSImportRule exponen .media
      if (rule.media && rule.media.mediaText) {
        const before = rule.media.mediaText;
        const after = mapQuery(before);
        if (after !== before) {
          try { rule.media.mediaText = after; CSS_FIX.rules++; } catch (e) { warn('mediaText:', before, e); }
        }
      }
      // FIX GPU: mix-blend-mode != normal en cualquier selector de la hoja
      // (plus-lighter en wrappers/capas). Los canvas en si los cubre la regla
      // <style> canvas{...!important} del bloque STRIP_BLENDS de abajo.
      if (CONFIG.STRIP_BLENDS && rule.style) {
        try {
          const mb = rule.style.mixBlendMode;
          if (mb && mb !== 'normal') {
            rule.style.mixBlendMode = 'normal';
            CSS_FIX.blends++;
          }
        } catch (e) { /* regla protegida: seguir */ }
      }
      if (rule.styleSheet) fixSheet(rule.styleSheet);               // @import
      if (rule.cssRules && rule.cssRules.length) fixRuleList(rule.cssRules); // anidadas
    }
  }
  function fixSheet(sheet) {
    if (!sheet) return;
    const t0 = performance.now();
    try { fixSheetInner(sheet); } finally { CSS_FIX.ms += performance.now() - t0; }
  }
  function fixSheetInner(sheet) {
    let rules;
    try { rules = sheet.cssRules; } catch (e) { return; } // hoja cross-origin: inaccesible (se avisa en el diagnostico)
    if (!rules || sheetSeen.get(sheet) === rules.length) return;
    sheetSeen.set(sheet, rules.length);
    fixRuleList(rules);
    CSS_FIX.sheets++;
  }
  function cssStatus() { // para el diagnostico: reglas coarse que quedan + hojas inaccesibles
    let left = 0;
    const blocked = [];
    const walk = (list) => {
      for (const r of list) {
        if (r.media && reCoarseLeft.test(r.media.mediaText)) left++;
        if (r.cssRules) walk(r.cssRules);
      }
    };
    for (const sh of document.styleSheets) {
      try { walk(sh.cssRules); } catch (e) { blocked.push(sh.href || '(inline)'); }
    }
    return { left, blocked };
  }
  function scanAllSheets() {
    CSS_FIX.scans++;
    for (const s of Array.from(document.styleSheets)) fixSheet(s);
    for (const s of (document.adoptedStyleSheets || [])) fixSheet(s);
  }

  // FIX GPU: regla dura para canvas. !important gana a cualquier style
  // inline/JS que el juego ponga en el elemento (el CSSOM de arriba no cubre
  // styles inline). Se inserta YA (document start) para que aplique desde el
  // primer canvas que cree el juego.
  if (CONFIG.STRIP_BLENDS) {
    whenRoot((root) => {
      try {
        const st = document.createElement('style');
        st.textContent = 'canvas{mix-blend-mode:normal!important}';
        (document.head || root).appendChild(st);
        log('blends: canvas con mix-blend-mode neutralizados (regla !important)');
      } catch (e) {
        warn('ERROR inyectando regla de blends:', e);
      }
    });
  }

  if (cssActive) {
    // <link rel=stylesheet> (incluidos los que el bundle anade luego al cargar
    // chunks perezosos): el evento load no burbujea, pero si se captura.
    window.addEventListener('load', (e) => {
      const t = e.target;
      if (t && t.tagName === 'LINK' && t.sheet) fixSheet(t.sheet);
    }, true);
    // <style> inline anadidos a <head>
    const styleObs = new MutationObserver((muts) => {
      for (const m of muts) for (const n of m.addedNodes) {
        if (n.nodeType === 1 && n.tagName === 'STYLE' && n.sheet) fixSheet(n.sheet);
      }
    });
    // subtree: en document-start <head> aun no existe; observamos desde la raiz.
    whenRoot((root) => styleObs.observe(root, { childList: true, subtree: true }));
    // Redes de seguridad (hojas ya cargadas / reglas insertadas despues)
    document.addEventListener('DOMContentLoaded', scanAllSheets);
    window.addEventListener('load', scanAllSheets);
    [300, 1000, 2500, 6000].forEach((ms) => setTimeout(scanAllSheets, ms));
    scanAllSheets();
    log('CSS: @media (pointer:coarse) se neutralizan en el CSSOM' +
        (CONFIG.HOVER_STYLES ? ' (+ estilos hover)' : ''));
  } else {
    log('CSS: sin tocar (DESKTOP_CSS=' + CONFIG.DESKTOP_CSS + ', LAYOUT=' + CONFIG.LAYOUT + ')');
  }

  // ===== 2) Viewport (movil nativo o escritorio virtual) ====================
  function deviceWidthNow() {
    const s = window.screen || {};
    const w = s.width || 0, h = s.height || 0;
    if (!w) return window.innerWidth || 390;
    const portrait = (w < h) || (window.matchMedia && window.matchMedia('(orientation: portrait)').matches);
    return portrait ? Math.min(w, h) : Math.max(w, h);
  }

  let guard = false;
  let metaObs = null;

  // Tokens de zoom del meta: con LOCK_ZOOM se congela la escala
  // (minimum=maximum) y user-scalable=no -> ni pinch ni doble-toque.
  function zoomTokens(scale) {
    return CONFIG.LOCK_ZOOM
      ? `minimum-scale=${scale}, maximum-scale=${scale}, user-scalable=no`
      : 'minimum-scale=0.1, maximum-scale=4, user-scalable=yes';
  }

  function buildContent() {
    if (CONFIG.LAYOUT === 'desktop') {
      const devW = deviceWidthNow();
      const scale = Math.max(0.1, Math.min(4, devW / CONFIG.DESKTOP_WIDTH)).toFixed(4);
      return `width=${CONFIG.DESKTOP_WIDTH}, initial-scale=${scale}, ${zoomTokens(scale)}, viewport-fit=cover`;
    }
    // Layout movil nativo: ancho real del dispositivo a escala 1:1. El CSS
    // responsive del juego se encarga del resto (el motor CSS ve el puntero
    // y el ancho reales) y la puerta JS sigue cerrada por matchMedia.
    return `width=device-width, initial-scale=1, ${zoomTokens('1')}, viewport-fit=cover`;
  }

  function watchMeta(m) {
    if (metaObs) metaObs.disconnect();
    metaObs = new MutationObserver(applyViewport);
    metaObs.observe(m, { attributes: true, attributeFilter: ['content'] });
  }

  function applyViewport() {
    if (guard) return;
    const m = document.querySelector('meta[name="viewport"]');
    if (!m) return;
    const want = buildContent();
    if (m.getAttribute('content') === want) { watchMeta(m); return; }
    guard = true;
    try {
      const before = m.getAttribute('content');
      m.setAttribute('content', want);
      watchMeta(m);
      if (before !== want) log('viewport:', before, '->', want);
    } finally {
      guard = false;
    }
  }

  applyViewport();
  const findObs = new MutationObserver(() => {
    if (document.querySelector('meta[name="viewport"]')) {
      applyViewport();
      findObs.disconnect();
    }
  });
  whenRoot((root) => findObs.observe(root, { childList: true, subtree: true }));

  let rt;
  const schedule = () => { clearTimeout(rt); rt = setTimeout(applyViewport, 120); };
  window.addEventListener('orientationchange', schedule);
  window.addEventListener('resize', schedule);

  // ===== 3) Verificacion diferida: ¿aplicaron los fixes? ====================
  // Reporte de canvas: ratio backing-store / tam CSS y blend computado.
  // Con el tope MAX_DPR + el fix de ResizeObserver (v4.5), el ratio debe ser
  // ~CONFIG.MAX_DPR. Si sale ~REAL_DPR (2.81 en un A16), devicePixelContentBox
  // Size sigue entregando pixeles fisicos sin escalar: mirar
  // window.__ffta2Patch.ro (mode/entries) para ver si el parche RO quedo en
  // 'off' o cayo al fallback de constructor.
  function canvasReport() {
    const cs = document.querySelectorAll('canvas');
    const n = cs.length;
    if (!n) return '(sin canvas todavia)';
    const out = [];
    const limit = CONFIG.MAX_DPR > 0 ? CONFIG.MAX_DPR + 0.35 : Infinity;
    let tot = 0, capped = 0;
    for (let i = 0; i < n; i++) {
      const c = cs[i];
      const r = c.getBoundingClientRect();
      if (!r.width || !c.width) continue;
      tot++;
      if (c.width / r.width <= limit) capped++;
      if (out.length < 12) {
        const ratio = +(c.width / r.width).toFixed(2);
        let blend = '';
        try {
          const b = getComputedStyle(c).mixBlendMode;
          if (b && b !== 'normal') blend = '/' + b;
        } catch (e) { /* sin acceso: omitir */ }
        out.push(ratio + blend);
      }
    }
    return n + ' canvas | ratio backing/CSS' + (CONFIG.STRIP_BLENDS ? ' (y blend si != normal)' : '') + ': [' + out.join(', ') + ']' +
           (tot ? ' | al tope dpr<=' + (CONFIG.MAX_DPR || 'n/a') + ': ' + capped + '/' + tot : '');
  }

  function checkCanvasDpr() {
    if (CONFIG.MAX_DPR <= 0) return;
    const cs = document.querySelectorAll('canvas');
    let total = 0, capped = 0;
    for (let i = 0; i < cs.length; i++) {
      const c = cs[i];
      const r = c.getBoundingClientRect();
      if (!r.width || !c.width) continue;
      total++;
      if (c.width / r.width <= CONFIG.MAX_DPR + 0.35) capped++;
    }
    if (total >= 2 && capped === total) {
      log('OK: ' + total + '/' + total + ' canvas respetan el tope dpr<=' + CONFIG.MAX_DPR +
          ' (fix v4.5 aplicado' + (ROE.entries ? ', ' + ROE.entries + ' entradas device-pixel-content-box escaladas' : '') + ')');
      return;
    }
    if (total >= 2 && capped < total / 2) {
      warn('!!! ' + (total - capped) + '/' + total + ' canvas NO reflejan el tope dpr<=' + CONFIG.MAX_DPR +
           ' (ratios ~' + REAL_DPR + '): devicePixelContentBoxSize de ResizeObserver esta reportando' +
           ' pixeles fisicos reales sin escalar. Parche RO: mode=' + ROE.mode + ' entries=' + ROE.entries + '.' +
           ' (Confirma con __ffta2Patch.canvasCheck() en partida.)');
    }
  }

  window.__ffta2Patch.canvasCheck = canvasReport;

  const startedAt = Date.now();
  setTimeout(() => {
    const vp = document.querySelector('meta[name="viewport"]');
    log('--- estado a los ' + (Date.now() - startedAt) + 'ms ---');
    log('matchMedia() interceptadas:', mmCalls);
    log('viewport actual:', vp ? vp.getAttribute('content') : '(sin meta viewport)');
    log('inner:', window.innerWidth + 'x' + window.innerHeight,
        '| dpr visto por el juego:', window.devicePixelRatio);
    log('canvas:', canvasReport());
    checkCanvasDpr();
    if (RF_MODE !== false) {
      log('READ_FREQUENTLY_2D: ctx CPU=' + RF.cpu + ' GPU=' + RF.gpu +
          ' | lecturas=' + RF.reads + ' copias=' + RF.copies + ' re-copias=' + RF.recopies);
    }
    log('ResizeObserver: mode=' + ROE.mode + ' | entradas device-px escaladas=' + ROE.entries +
        ' | lecturas=' + ROE.reads);
    if (cssActive) {
      scanAllSheets();
      const st = cssStatus();
      log('CSS: hojas=' + CSS_FIX.sheets + ' reglas @media reescritas=' + CSS_FIX.rules +
          ' (' + CSS_FIX.ms.toFixed(1) + 'ms) | pointer:coarse restantes=' + st.left + ' (esperado 0)' +
          ' | mix-blend-mode neutralizados=' + CSS_FIX.blends);
      if (st.blocked.length) warn('!!! hojas inaccesibles (cross-origin), no se pueden reescribir:', st.blocked.join(', '));
      if (!CSS_FIX.rules) warn('!!! no se reescribio ninguna regla: el CSS movil sigue activo');
    }
    const bodyText = (document.body && document.body.innerText) || '';
    if (/play on a pc/i.test(bodyText)) {
      warn('!!! DETECTADO "Play on a PC" en el DOM — el parche NO esta surtiendo efecto');
    } else {
      log('OK: no se detecta "Play on a PC" en el DOM');
    }
    log('=== patch.js FINALIZADO ===');
  }, 3000);

  // Segunda y tercera pasada de diagnostico (los canvas del juego pueden
  // aparecer mas tarde, tras login/carga de ROM).
  [10000, 35000].forEach((ms) => setTimeout(() => {
    log('canvas(' + ms + 'ms):', canvasReport());
    checkCanvasDpr();
    if (RF_MODE !== false && ms >= 35000) {
      log('readFreq(' + ms + 'ms):', JSON.stringify(RF));
      log('resizeObs(' + ms + 'ms):', JSON.stringify(ROE));
    }
  }, ms));

  // ===== 3b) Medidor de FPS (para A/B de configuraciones) ===================
  // Cuenta frames via rAF. Logea cada 5s durante el primer minuto y luego
  // cada 30s, con min/avg de la ultima media docena de ventanas. El historial
  // numerico queda en window.__ffta2Patch.fps (array). Coste ~0.
  // Con FRAME_CAP activo mide los fps efectivos (los que ve el usuario).
  (function fpsMeter() {
    const hist = [];
    window.__ffta2Patch.fps = hist;
    let frames = 0, t0 = performance.now(), wins = 0;
    function loop() {
      frames++;
      const now = performance.now();
      if (now - t0 >= 5000) {
        const fps = Math.round(frames * 1000 / (now - t0));
        hist.push(fps);
        frames = 0; t0 = now; wins++;
        if (wins <= 12 || wins % 6 === 0) {
          const last6 = hist.slice(-6);
          const avg = Math.round(last6.reduce((a, b) => a + b, 0) / last6.length);
          log('FPS:', fps, '| min/avg (ultimas 6 ventanas):', Math.min.apply(null, last6), '/', avg);
        }
      }
      requestAnimationFrame(loop);
    }
    requestAnimationFrame(loop);
  })();

  // ===== 3c) Reordenar personajes con el dedo (v4.6) ========================
  // Pulsacion larga arma el arrastre; el resto de gestos sigue siendo scroll.
  // Ver el changelog v4.6.0 para la causa. Telemetria: __ffta2Patch.sortTouch.
  const ST = { on: !!CONFIG.SORT_TOUCH_FIX, armed: 0, cancelled: 0, rescued: 0 };
  window.__ffta2Patch.sortTouch = ST;
  if (ST.on) (function sortTouchFix() {
    const SEL = '[data-sortable-place]';
    const HOLD_MS = CONFIG.SORT_HOLD_MS;

    // px CSS por px fisico (dip). Con el viewport virtual de 1920px en un
    // movil de ~412dip salen ~4.7 px CSS por dip: la tolerancia hay que
    // darla en dip o 8 px CSS serian apenas ~1.7dip (temblor del dedo).
    const slopCss = () => {
      const sw = (window.screen && screen.width) || window.innerWidth || 1;
      const ratio = Math.min(8, Math.max(1, (window.innerWidth || sw) / sw));
      return CONFIG.SORT_SLOP_DIP * ratio;
    };

    // Solo evitar seleccion de texto / callout (NO touch-action: eso quitaria
    // el scroll sobre las tarjetas).
    const css = SEL + '{-webkit-user-select:none!important;user-select:none!important;' +
                '-webkit-touch-callout:none!important}';
    const addStyle = () => {
      if (document.getElementById('ffta2-sortable-touch-fix')) return;
      const root = document.head || document.documentElement;
      if (!root) return;
      const st = document.createElement('style');
      st.id = 'ffta2-sortable-touch-fix';
      st.textContent = css;
      root.appendChild(st);
    };
    addStyle();
    document.addEventListener('DOMContentLoaded', addStyle);

    let pending = null;  // pulsacion larga en espera
    let armed = false;   // arrastre armado -> bloquear scroll
    let lastPt = null;   // ultimo punto del dedo con el arrastre armado
    let guards = [];     // nodos con su propio touchmove no pasivo (ver v4.7.1)

    // Bloqueo de scroll registrado EN los nodos del toque (no solo en document):
    // al cruzar Active<->Reserve el juego desmonta el nodo de origen y el
    // touchmove, que sigue yendo a el, ya no llega a document.
    const blockScroll = (ev) => { if (armed && ev.cancelable) ev.preventDefault(); };
    const addGuard = (node) => {
      if (!node || !node.addEventListener || guards.indexOf(node) !== -1) return;
      node.addEventListener('touchmove', blockScroll, { passive: false });
      guards.push(node);
    };
    const clearGuards = () => {
      for (const n of guards) n.removeEventListener('touchmove', blockScroll);
      guards = [];
    };

    const cancelPending = () => {
      if (!pending) return;
      clearTimeout(pending.timer);
      pending = null;
      ST.cancelled++;
    };

    // 1) Retener el pointerdown tactil hasta confirmar la pulsacion larga.
    //    stopPropagation en captura (document): el handler de Preact, que
    //    esta en el propio elemento, no lo recibe todavia.
    document.addEventListener('pointerdown', (e) => {
      if (!e.isTrusted || e.pointerType !== 'touch' || !e.isPrimary) return;
      const el = e.target && e.target.closest && e.target.closest(SEL);
      if (!el) return;
      e.stopPropagation();
      if (pending) { clearTimeout(pending.timer); pending = null; }
      clearGuards();
      addGuard(e.target);
      addGuard(el);

      const sx = e.clientX, sy = e.clientY, id = e.pointerId;
      pending = {
        sx, sy, slop: slopCss(),
        timer: setTimeout(() => {
          pending = null;
          if (!el.isConnected) return;
          armed = true;
          lastPt = null;
          ST.armed++;
          try { navigator.vibrate && navigator.vibrate(12); } catch (_) {}
          el.dispatchEvent(new PointerEvent('pointerdown', {
            bubbles: true, cancelable: true, composed: true,
            pointerId: id, pointerType: 'mouse', isPrimary: true,
            button: 0, buttons: 1, clientX: sx, clientY: sy,
          }));
        }, HOLD_MS),
      };
    }, true);

    // 2) Si se mueve antes de tiempo -> es scroll, no arrastre.
    window.addEventListener('pointermove', (e) => {
      if (pending && e.isTrusted &&
          Math.hypot(e.clientX - pending.sx, e.clientY - pending.sy) > pending.slop) {
        cancelPending();
      }
      if (armed && e.isTrusted && e.pointerType === 'touch') {
        lastPt = { x: e.clientX, y: e.clientY, id: e.pointerId };
      }
    }, true);

    // 2b) Red de seguridad (v4.7.1): si el navegador cancela el gesto con el
    //     arrastre armado y ya en movimiento, lo cerramos como SOLTAR en el
    //     ultimo punto en vez de dejar que el juego lo revierta. Debe
    //     registrarse ANTES que `end` (para correr primero).
    window.addEventListener('pointercancel', (e) => {
      if (!armed || !lastPt || !e.isTrusted || e.pointerType !== 'touch') return;
      e.stopImmediatePropagation();
      const pt = lastPt;
      armed = false; lastPt = null; clearGuards();
      ST.rescued++;
      window.dispatchEvent(new PointerEvent('pointerup', {
        bubbles: true, cancelable: true, composed: true,
        pointerId: pt.id, pointerType: 'mouse', isPrimary: true,
        button: 0, buttons: 0, clientX: pt.x, clientY: pt.y,
      }));
    }, true);

    // 3) Fin del gesto: limpiar estado.
    const end = () => {
      if (pending) cancelPending();
      armed = false;
      lastPt = null;
      clearGuards();
    };
    window.addEventListener('pointerup', end, true);
    window.addEventListener('pointercancel', end, true);
    window.addEventListener('touchend', end, true);
    window.addEventListener('touchcancel', end, true);

    // 4) Armado: impedir que el navegador haga scroll (evita el pointercancel).
    document.addEventListener('touchmove', (e) => {
      if (armed && e.cancelable) e.preventDefault();
    }, { passive: false, capture: true });

    // 5) Sin menu contextual del long-press sobre las tarjetas.
    document.addEventListener('contextmenu', (e) => {
      if (e.target && e.target.closest && e.target.closest(SEL)) e.preventDefault();
    }, true);

    log('sortTouch: pulsacion larga ' + HOLD_MS + 'ms, tolerancia ' +
        CONFIG.SORT_SLOP_DIP + 'dip (~' + slopCss().toFixed(0) + 'px CSS)');
  })();

  // ===== 3d) Zoom/desplazamiento del mapa con el dedo (v4.7) ================
  // touch-action:none en los canvas del mapa para que el navegador no robe el
  // pellizco / arrastre (pointercancel). Ver el changelog v4.7.0.
  const MT = { on: !!CONFIG.MAP_TOUCH_FIX };
  window.__ffta2Patch.mapTouch = MT;
  if (MT.on) (function mapTouchFix() {
    // .battle-view : canvas del combate (main-*.js lo crea con esa clase)
    // #view        : canvas del mapa del mundo / escena principal
    const css = 'canvas.battle-view,canvas#view,.battle-view,#view{' +
                'touch-action:none!important;' +
                '-webkit-user-select:none!important;user-select:none!important;' +
                '-webkit-touch-callout:none!important}';
    const addStyle = () => {
      if (document.getElementById('ffta2-map-touch-fix')) return;
      const root = document.head || document.documentElement;
      if (!root) return;
      const st = document.createElement('style');
      st.id = 'ffta2-map-touch-fix';
      st.textContent = css;
      root.appendChild(st);
    };
    addStyle();
    document.addEventListener('DOMContentLoaded', addStyle);

    // Telemetria: cuantos pointercancel tactiles llegan a un canvas del mapa
    // (con el fix deberia ser ~0 durante un pellizco). Ver
    // __ffta2Patch.mapTouch.cancels desde chrome://inspect.
    MT.cancels = 0;
    window.addEventListener('pointercancel', (e) => {
      if (e.pointerType === 'touch' && e.target && e.target.closest &&
          e.target.closest('canvas.battle-view, canvas#view')) MT.cancels++;
    }, true);

    log('mapTouch: touch-action:none en canvas del mapa (pellizco/zoom con el dedo)');
  })();

  log('patch.js cargado: layout=' + CONFIG.LAYOUT +
      ', css=' + (cssActive ? 'desktop' : 'nativo') + ', pointer=fine, zoom=' + (CONFIG.LOCK_ZOOM ? 'bloqueado' : 'libre') +
      ', dpr<=' + (CONFIG.MAX_DPR || 'real') +
      ', blends=' + (CONFIG.STRIP_BLENDS ? 'neutralizados' : 'originales') +
      (CONFIG.FRAME_CAP ? (', frameCap=' + CONFIG.FRAME_CAP + 'fps') : '') +
      ', renderScale=' + (RS.on ? CONFIG.RENDER_SCALE.toFixed(3) : 'off') +
      ', readFreq=' + RF.mode +
      ', roDevPx=' + (ROE.on ? 'escalado x' + ROE.scale.toFixed(4) : 'off') +
      ', sortTouch=' + (ST.on ? CONFIG.SORT_HOLD_MS + 'ms' : 'off') +
      ', mapTouch=' + (MT.on ? 'on' : 'off'));
})();