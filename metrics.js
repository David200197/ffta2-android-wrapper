// metrics.js - recolector de metricas EN PAGINA para ffta2-android-wrapper (SOLO DEV)
// ============================================================================
// v2 (atribucion): ademas de lo de v1, identifica QUE se esta acumulando:
//   - Objetos WebGL vivos (texturas, framebuffers, ...) contando
//     create*/delete* parcheando el PROTOTIPO (pilla contextos creados ANTES
//     de la inyeccion, mismo truco que con WebAssembly.Memory.grow).
//   - Bytes subidos a la GPU por texImage2D / texSubImage2D / texStorage2D
//     (estimados: w*h*4 o el byteLength del fuente).
//   - Listeners atribuidos POR OBJETIVO (window/document/canvas/...) y, para
//     window/document, POR TIPO DE EVENTO (window-local: se resetea cada muestra).
// Diagnostico v1 confirmado: la memoria GPU (gfx) crece ~230 MB/min en combate
// y se libera al terminar; hu/wasm/dom estables. v2 responde: ¿texturas vivas
// creciendo (fuga del juego) o subidas gigantes (churn) o nada de eso (cache
// interna del renderer)?
//
// Este archivo NO se empaqueta en el APK y NO modifica patch.js ni el juego.
// Lo inyecta "dev.bat metrics" via Chrome DevTools Protocol (el mismo canal que
// usa shot-html) en la pagina ya cargada. Al cerrar la sesion (Ctrl+C) o al
// recargar la pagina, desaparece solo.
//
// Que mide (cada SAMPLE_MS, por defecto 5s) - cada muestra es UNA linea JSON:
//   fps / f1       frames por segundo (media del window) y peor segundo completo
//   gp95 / gmax    percentil 95 y maximo de separacion entre frames (ms) = jank
//   rn / rms / rmx no de callbacks rAF, ms totales y ms max de ejecucion
//                  (si rms crece con el tiempo => el trabajo por frame crece)
//   lt / ltm / ltx long tasks (>50ms): no, ms totales, ms max
//   hu / ht / hl   heap JS usado/total/limite en MB (hu subiendo sin parar = leak)
//   gc             no de GCs mayores detectados en el window (salto abajo de hu)
//   dom            nodos DOM totales
//   cvn / cvmb     no de canvas y MB estimados de backing-store (ancho*alto*4)
//   cvr            1 si algun canvas cambio de tamano en este window
//   ts / ti        setTimeout / setInterval "activos" (aprox; crecimiento = leak)
//   la / lr / ln   addEventListener / removeEventListener del window + neto
//   law / ltg /lte (v2) adds del window; top-3 POR OBJETIVO ("canvas:210,...")
//                  y POR TIPO en window/document ("pointermove:180,...")
//   tc/td/tl  fc/fd/fl  rc/rd/rl  bc/bd/bl  pc/pd/pl  sc/sd/sl  vc/vd/vl
//                  (v2) WebGL acumulado create/delete + VIVOS para texturas,
//                  framebuffers, renderbuffers, buffers, programs, shaders y
//                  vertex arrays. tl creciendo = fuga de texturas del juego.
//   tx / txb       (v2) llamadas texImage2D del window y MB estimados subidos
//   tsx / tsxb     (v2) idem texSubImage2D
//   tst            (v2) llamadas texStorage2D/3D
//   ct / ctb       (v2.1) llamadas copyTexImage2D + copyTexSubImage2D y MB copiados
//                  (unico camino de llenar una textura sin texImage2D). Si ctb ~ fuga => entra por aqui
//   t3 / t3b       (v2.1) llamadas texImage3D/texSubImage3D y MB estimados
//   g2 / osc       (v2) getContext('2d') y OffscreenCanvas acumulados
//   wmb / wg       memoria WebAssembly seguida en MB / KB crecidos en el window
//   ib / ab / ac   acumulados: createImageBitmap / AudioBufferSourceNode.start /
//                  AudioContext creados desde la inyeccion
//   gl             contextos webgl creados desde la inyeccion
//   wsn / wso      WebSockets totales / abiertos
//   med / res      elementos audio|video / entradas de performance 'resource'
//   vis            document.visibilityState
//   evs            eventos del window (visibilidad, contextlost...)
//   pf             ultimo FPS del medidor de patch.js (cruce de verificacion)
//
// Eventos sueltos (type:"ev"): wasm-grow, js-error, webglcontextlost,
// webglcontextrestored y las marcas manuales window.__ffta2Metrics.mark("x").
//
// Doble canal de salida (redundante a proposito):
//   1) console.log("[ffta2-metrics]"+json)  -> lo pesca dev.ps1 desde logcat
//   2) buffer interno -> window.__ffta2Metrics.drain() -> lo lee dev.ps1 por CDP
// Cada objeto lleva "id" monotono; dev.ps1 deduplica por id.
//
// Sintaxis especial: el archivo es UNA EXPRESION  (function (opts) { ... })
// para poder inyectarlo como  (metrics.js)(window.__FFTA2_METRICS_OPTS).
// Devuelve el objeto "env" con la foto inicial (dpr, canvasCheck, etc).
// ============================================================================

(function (opts) {
  'use strict';

  opts = opts || {};
  var SAMPLE_MS = (typeof opts.sampleMs === 'number' && opts.sampleMs >= 500) ? opts.sampleMs : 5000;
  var TAG = '[ffta2-metrics]';

  // Ya hay un colector vivo en esta pagina: no duplicar.
  if (window.__ffta2Metrics && window.__ffta2Metrics.running) {
    return { alreadyRunning: true, v: '2.1.0' };
  }

  var VERSION = '2.1.0';
  var id = (typeof opts.startId === 'number' && opts.startId > 0) ? opts.startId : 0;
  var buffer = [];

  function nowMs() { return Date.now(); }
  function perfNow() {
    return (typeof performance !== 'undefined' && performance.now) ? performance.now() : Date.now();
  }

  // ---------------------------------------------------------------- salida --
  function pushOut(obj) {
    id++;
    obj.id = id;
    obj.t = nowMs();
    buffer.push(obj);
    if (buffer.length > 600) buffer.splice(0, buffer.length - 600); // ~50 min a 5s
    try { console.log(TAG + JSON.stringify(obj)); } catch (e) { /* noop */ }
  }

  // ------------------------------------------------------------ estado -----
  var st = {
    t0: perfNow(),
    // frames
    frames: 0, lastFrameT: -1, gaps: [], secMap: {},
    rafN: 0, rafMs: 0, rafMax: 0,
    // long tasks
    ltN: 0, ltMs: 0, ltMax: 0,
    // timers / listeners (contadores aproximados)
    tSet: 0, tIv: 0, lsnAdd: 0, lsnRem: 0,
    // v2: atribucion de listeners (window-local, se resetea cada muestra)
    lsnTgt: {}, lsnTyp: {},
    // v2: objetos WebGL acumulados [creados, borrados] por tipo
    glc: { t: [0, 0], f: [0, 0], r: [0, 0], b: [0, 0], p: [0, 0], s: [0, 0], v: [0, 0] },
    // v2: subidas de texturas del window (llamadas y bytes estimados)
    txN: 0, txB: 0, tsxN: 0, tsxB: 0, tstN: 0,
    // v2.1: copyTex* y texImage3D
    ctN: 0, ctB: 0, t3N: 0, t3B: 0,
    // v2: contextos 2d y OffscreenCanvas acumulados
    g2: 0, osc: 0,
    // wasm
    wasmList: [], wasmGrowWin: 0,
    // acumulados
    ib: 0, absn: 0, acN: 0, glN: 0, wsN: 0,
    // varios
    evs: [], prevHu: -1, gcWin: 0, cvSig: null, lastErrT: 0,
    // window actual
    winStart: perfNow()
  };

  // ------------------------------------------------------- parche de rAF ---
  // Envuelve requestAnimationFrame para: (a) contar vsyncs reales (varios
  // callbacks pueden compartir el mismo t), (b) medir cuanto tarda cada
  // callback. rn creciendo con fps estable = se estan acumulando bucles rAF.
  var rafOK = false;
  var oST = null; // setTimeout original (el sampler usa este para no contarse)
  try {
    var origRAF = window.requestAnimationFrame ? window.requestAnimationFrame.bind(window) : null;
    if (origRAF && !window.__ffta2MetricsRAFPatched) {
      window.__ffta2MetricsRAFPatched = true;
      window.requestAnimationFrame = function (cb) {
        return origRAF(function (t) {
          var s = perfNow();
          try { cb(t); } finally {
            var d = perfNow() - s;
            st.rafN++; st.rafMs += d; if (d > st.rafMax) st.rafMax = d;
          }
          noteFrame(t);
        });
      };
      rafOK = true;
    }
  } catch (e) { /* noop */ }

  function noteFrame(t) {
    // Los callbacks del MISMO frame reciben el mismo t: solo cuentan como
    // frame nuevo si t avanza (>1ms desde el ultimo).
    if (t > st.lastFrameT + 1) {
      if (st.lastFrameT >= 0) st.gaps.push(t - st.lastFrameT);
      st.frames++;
      var sec = Math.floor(t / 1000);
      st.secMap[sec] = (st.secMap[sec] || 0) + 1;
    }
    st.lastFrameT = t;
  }

  // ---------------------------------------------------- long tasks ---------
  try {
    if (typeof PerformanceObserver !== 'undefined') {
      var po = new PerformanceObserver(function (list) {
        var es = list.getEntries();
        for (var i = 0; i < es.length; i++) {
          var d = es[i].duration;
          st.ltN++; st.ltMs += d; if (d > st.ltMax) st.ltMax = d;
        }
      });
      po.observe({ entryTypes: ['longtask'] });
    }
  } catch (e) { /* WebView sin longtask: seguir sin el */ }

  // ---------------------------------------------------- timers -------------
  try {
    oST = window.setTimeout;
    var oSI = window.setInterval;
    var oCT = window.clearTimeout;
    var oCI = window.clearInterval;
    window.setTimeout = function () { st.tSet++; return oST.apply(window, arguments); };
    window.setInterval = function () { st.tIv++; return oSI.apply(window, arguments); };
    window.clearTimeout = function (h) { if (h) { if (st.tSet > 0) st.tSet--; } return oCT.apply(window, arguments); };
    window.clearInterval = function (h) { if (h) { if (st.tIv > 0) st.tIv--; } return oCI.apply(window, arguments); };
  } catch (e) { /* noop */ }

  var sched = (typeof oST === 'function')
    ? function (fn, ms) { return oST.call(window, fn, ms); }
    : function (fn, ms) { return window.setTimeout(fn, ms); };

  // ---------------------------------------------------- listeners ----------
  // v2: ademas del contador global (v1), atribuye POR OBJETIVO y, cuando el
  // objetivo es window/document, POR TIPO DE EVENTO. Solo window-local: lo
  // que se agrego EN ESTE window de muestreo (reset en cada muestra). Con esto
  // se distingue "945 adds/min de churn inofensivo" de "fuga real".
  try {
    var proto = window.EventTarget && window.EventTarget.prototype;
    if (proto && !Object.prototype.hasOwnProperty.call(proto, '__ffta2MetricsPatched')) {
      Object.defineProperty(proto, '__ffta2MetricsPatched', { value: 1, enumerable: false });
      var oAEL = proto.addEventListener;
      var oREL = proto.removeEventListener;
      proto.addEventListener = function () {
        st.lsnAdd++;
        try {
          var tgt = (this === window) ? 'window' : ((this === document) ? 'document' : '');
          if (!tgt) {
            tgt = (this && this.nodeName) ? String(this.nodeName).toLowerCase()
                 : ((this && this.constructor && this.constructor.name) ? String(this.constructor.name) : 'other');
          }
          if (st.lsnTgt[tgt] === undefined) {
            var nk = 0;
            for (var kk in st.lsnTgt) { nk++; }
            if (nk >= 48) tgt = 'other'; // tope de claves: el resto al saco comun
          }
          st.lsnTgt[tgt] = (st.lsnTgt[tgt] || 0) + 1;
          if (tgt === 'window' || tgt === 'document') {
            var et = String(arguments[0] || '?');
            if (st.lsnTyp[et] === undefined) {
              var nt = 0;
              for (var kt in st.lsnTyp) { nt++; }
              if (nt >= 32) et = 'other';
            }
            st.lsnTyp[et] = (st.lsnTyp[et] || 0) + 1;
          }
        } catch (eL) { /* noop */ }
        return oAEL.apply(this, arguments);
      };
      proto.removeEventListener = function () { st.lsnRem++; return oREL.apply(this, arguments); };
    }
  } catch (e) { /* noop */ }

  // ---------------------------------------------------- WebAssembly --------
  // El nucleo del emulador NDS vive en WASM: si su Memory crece sin parar,
  // el emulador esta acumulando estado. Se parchea el PROTOTIPO para pillar
  // tambien instancias creadas ANTES de la inyeccion (el grow pasa por aqui).
  var wasmOK = false;
  function trackMem(m, bytes) {
    for (var i = 0; i < st.wasmList.length; i++) {
      if (st.wasmList[i].m === m) { st.wasmList[i].b = bytes; return; }
    }
    st.wasmList.push({ m: m, b: bytes });
    if (st.wasmList.length > 32) st.wasmList.shift();
  }
  try {
    var WAM = window.WebAssembly;
    if (WAM && WAM.Memory && WAM.Memory.prototype && WAM.Memory.prototype.grow &&
        !WAM.Memory.prototype.__ffta2MetricsPatched) {
      var oGrow = WAM.Memory.prototype.grow;
      WAM.Memory.prototype.grow = function () {
        var before = (this.buffer && this.buffer.byteLength) || 0;
        var r = oGrow.apply(this, arguments);
        var after = (this.buffer && this.buffer.byteLength) || 0;
        trackMem(this, after);
        st.wasmGrowWin += Math.max(0, after - before);
        pushOut({ type: 'ev', ev: 'wasm-grow', kb: Math.round(after / 1024), dkb: Math.round((after - before) / 1024) });
        return r;
      };
      try {
        Object.defineProperty(WAM.Memory.prototype, '__ffta2MetricsPatched', { value: 1, enumerable: false });
      } catch (e2) { /* noop */ }
      var oMem = WAM.Memory;
      var WrappedMem = function (init) {
        var m = new oMem(init);
        trackMem(m, (m.buffer && m.buffer.byteLength) || 0);
        return m;
      };
      try { WrappedMem.prototype = oMem.prototype; } catch (e3) { /* noop */ }
      window.WebAssembly.Memory = WrappedMem;
      wasmOK = true;
    }
  } catch (e) { /* noop */ }

  // ------------------------------------------- audio / bitmaps / ws / gl ----
  try {
    var oCIB = window.createImageBitmap;
    if (oCIB && !window.__ffta2MetricsCIB) {
      window.__ffta2MetricsCIB = 1;
      window.createImageBitmap = function () { st.ib++; return oCIB.apply(window, arguments); };
    }
  } catch (e) { /* noop */ }

  try {
    var ABSN = window.AudioBufferSourceNode;
    if (ABSN && ABSN.prototype && ABSN.prototype.start && !ABSN.prototype.__ffta2MetricsPatched) {
      var oStart = ABSN.prototype.start;
      ABSN.prototype.start = function () { st.absn++; return oStart.apply(this, arguments); };
      Object.defineProperty(ABSN.prototype, '__ffta2MetricsPatched', { value: 1, enumerable: false });
    }
  } catch (e) { /* noop */ }

  try {
    var AC = window.AudioContext || window.webkitAudioContext;
    if (AC) {
      var oAC = AC;
      var WrappedAC = function () {
        var c = new oAC();
        st.acN++;
        pushOut({ type: 'ev', ev: 'audio-context', open: (st.acN) });
        return c;
      };
      try { WrappedAC.prototype = oAC.prototype; } catch (e4) { /* noop */ }
      if (window.AudioContext) window.AudioContext = WrappedAC;
      else window.webkitAudioContext = WrappedAC;
    }
  } catch (e) { /* noop */ }

  try {
    var oWS = window.WebSocket;
    if (oWS && !window.__ffta2MetricsWS) {
      window.__ffta2MetricsWS = 1;
      var wsList = [];
      var WrappedWS = function (url, protocols) {
        var w = (arguments.length > 1) ? new oWS(url, protocols) : new oWS(url);
        st.wsN++; wsList.push(w);
        if (wsList.length > 32) wsList.shift();
        return w;
      };
      try {
        WrappedWS.prototype = oWS.prototype;
        var k;
        for (k in oWS) { if (!(k in WrappedWS)) { try { WrappedWS[k] = oWS[k]; } catch (e5) { /* noop */ } } }
      } catch (e6) { /* noop */ }
      window.WebSocket = WrappedWS;
      st.wsOpenFn = function () {
        var n = 0;
        for (var i = 0; i < wsList.length; i++) { try { if (wsList[i].readyState === 1) n++; } catch (e7) { /* noop */ } }
        return n;
      };
    }
  } catch (e) { /* noop */ }

  try {
    if (window.HTMLCanvasElement && HTMLCanvasElement.prototype &&
        HTMLCanvasElement.prototype.getContext &&
        !HTMLCanvasElement.prototype.__ffta2MetricsPatched) {
      var oGC = HTMLCanvasElement.prototype.getContext;
      HTMLCanvasElement.prototype.getContext = function (type) {
        if (type && /webgl/i.test(String(type))) st.glN++;
        else if (type === '2d') st.g2++; // v2: contextos 2d (cvn solo cuenta canvas)
        return oGC.apply(this, arguments);
      };
      Object.defineProperty(HTMLCanvasElement.prototype, '__ffta2MetricsPatched', { value: 1, enumerable: false });
    }
  } catch (e) { /* noop */ }

  // ---------------------------------------------------- OffscreenCanvas ----
  try {
    var OC = window.OffscreenCanvas;
    if (OC && !OC.__ffta2MetricsPatched) {
      var oOC = OC;
      var WrappedOC = function (w, h) {
        var c = new oOC(w, h);
        st.osc++;
        return c;
      };
      try { WrappedOC.prototype = oOC.prototype; } catch (e17) { /* noop */ }
      try { Object.defineProperty(WrappedOC, '__ffta2MetricsPatched', { value: 1, enumerable: false }); } catch (e18) { /* noop */ }
      window.OffscreenCanvas = WrappedOC;
    }
  } catch (e) { /* noop */ }

  // ------------------------------------------- WebGL: objetos y texturas --
  // v2: cuenta create*/delete* de objetos GL parcheando el PROTOTIPO (vale
  // para contextos creados ANTES de la inyeccion, como con WebAssembly).
  // "vivos" = creados - borrados. Si la memoria GPU (gfx del dumpsys) crece
  // pero NINGUN vivo crece => la acumulacion es interna del renderer
  // (raster/cache), no objetos GL del juego.
  // Las dos sobrecargas reales:
  //   texImage2D(target, level, iformat, w, h, border, ...)      -> w*h*4
  //   texImage2D(target, level, iformat, format, type, fuente)  -> bytes del fuente
  //   texSubImage2D(target, level, x, y, w, h, format, type, px) -> w*h*4
  //   texSubImage2D(target, level, x, y, format, type, fuente)   -> bytes del fuente
  function srcBytes(s) {
    if (!s) { return 0; }
    try {
      if (s.byteLength) { return s.byteLength; }                      // ArrayBufferView
      if (s.data && s.data.byteLength) { return s.data.byteLength; }  // ImageData
      var w = s.width || s.videoWidth || 0;
      var h = s.height || s.videoHeight || 0;
      return w * h * 4;                       // img/canvas/video/ImageBitmap
    } catch (e) { return 0; }
  }
  var glProtoOK = false;
  function wrapGL(P) {
    if (!P) { return; }
    try {
      if (P.__ffta2MetricsPatched || typeof P.createTexture !== 'function') { return; }
      Object.defineProperty(P, '__ffta2MetricsPatched', { value: 1, enumerable: false });
      var pairs = [
        ['createTexture', 'deleteTexture', 't'],
        ['createFramebuffer', 'deleteFramebuffer', 'f'],
        ['createRenderbuffer', 'deleteRenderbuffer', 'r'],
        ['createBuffer', 'deleteBuffer', 'b'],
        ['createProgram', 'deleteProgram', 'p'],
        ['createShader', 'deleteShader', 's'],
        ['createVertexArray', 'deleteVertexArray', 'v']
      ];
      for (var i = 0; i < pairs.length; i++) {
        (function (pair) {
          var mk = pair[0], del = pair[1], key = pair[2];
          if (typeof P[mk] === 'function') {
            var oMk = P[mk];
            P[mk] = function () { st.glc[key][0]++; return oMk.apply(this, arguments); };
          }
          if (typeof P[del] === 'function') {
            var oDel = P[del];
            P[del] = function () { st.glc[key][1]++; return oDel.apply(this, arguments); };
          }
        })(pairs[i]);
      }
      if (typeof P.texImage2D === 'function') {
        var oTI = P.texImage2D;
        P.texImage2D = function () {
          st.txN++;
          var a = arguments;
          st.txB += (a.length >= 6 && typeof a[5] === 'number')
            ? (a[3] || 0) * (a[4] || 0) * 4
            : srcBytes(a[a.length - 1]);
          return oTI.apply(this, arguments);
        };
      }
      if (typeof P.texSubImage2D === 'function') {
        var oTS = P.texSubImage2D;
        P.texSubImage2D = function () {
          st.tsxN++;
          var a = arguments;
          st.tsxB += (a.length >= 8 && typeof a[5] === 'number')
            ? (a[4] || 0) * (a[5] || 0) * 4
            : srcBytes(a[a.length - 1]);
          return oTS.apply(this, arguments);
        };
      }
      // v2.1: copyTexImage2D(t,l,ifmt,x,y,w,h,border) / copyTexSubImage2D(t,l,xo,yo,x,y,w,h)
      if (typeof P.copyTexImage2D === 'function') {
        var oCI = P.copyTexImage2D;
        P.copyTexImage2D = function () {
          st.ctN++; st.ctB += (arguments[5] || 0) * (arguments[6] || 0) * 4;
          return oCI.apply(this, arguments);
        };
      }
      if (typeof P.copyTexSubImage2D === 'function') {
        var oCS = P.copyTexSubImage2D;
        P.copyTexSubImage2D = function () {
          st.ctN++; st.ctB += (arguments[6] || 0) * (arguments[7] || 0) * 4;
          return oCS.apply(this, arguments);
        };
      }
      // v2.1: texImage3D(t,l,ifmt,w,h,d,border,fmt,type,src) / texSubImage3D(t,l,xo,yo,zo,w,h,d,...)
      if (typeof P.texImage3D === 'function') {
        var oT3 = P.texImage3D;
        P.texImage3D = function () {
          st.t3N++; st.t3B += (arguments[3] || 0) * (arguments[4] || 0) * (arguments[5] || 1) * 4;
          return oT3.apply(this, arguments);
        };
      }
      if (typeof P.texSubImage3D === 'function') {
        var oTS3 = P.texSubImage3D;
        P.texSubImage3D = function () {
          st.t3N++; st.t3B += (arguments[5] || 0) * (arguments[6] || 0) * (arguments[7] || 1) * 4;
          return oTS3.apply(this, arguments);
        };
      }
      if (typeof P.texStorage2D === 'function') {
        var oTST = P.texStorage2D;
        P.texStorage2D = function () {
          st.tstN++;
          st.txB += (arguments[3] || 0) * (arguments[4] || 0) * 4 * (arguments[1] || 1);
          return oTST.apply(this, arguments);
        };
      }
      glProtoOK = true;
    } catch (e) { /* noop */ }
  }
  try {
    wrapGL(window.WebGLRenderingContext && window.WebGLRenderingContext.prototype);
    wrapGL(window.WebGL2RenderingContext && window.WebGL2RenderingContext.prototype);
  } catch (e) { /* noop */ }

  // ------------------------------------------------------- eventos globales -
  try {
    document.addEventListener('webglcontextlost', function () { st.evs.push('webglcontextlost'); pushOut({ type: 'ev', ev: 'webglcontextlost' }); }, true);
    document.addEventListener('webglcontextrestored', function () { st.evs.push('webglcontextrestored'); }, true);
    document.addEventListener('visibilitychange', function () {
      var v = 'vis:' + document.visibilityState;
      st.evs.push(v);
    }, true);
  } catch (e) { /* noop */ }

  try {
    window.addEventListener('error', function (ev) {
      var t = nowMs();
      if (t - st.lastErrT < 2000) return; // no inundar
      st.lastErrT = t;
      var msg = '';
      try {
        msg = String(ev && ev.message ? ev.message : 'error').slice(0, 100);
        if (ev && ev.filename) msg += ' @' + String(ev.filename).slice(-60) + ':' + ev.lineno;
      } catch (e8) { /* noop */ }
      pushOut({ type: 'ev', ev: 'js-error', msg: msg });
    }, true);
    window.addEventListener('unhandledrejection', function () {
      var t = nowMs();
      if (t - st.lastErrT >= 2000) { st.lastErrT = t; pushOut({ type: 'ev', ev: 'unhandled-rejection' }); }
    }, true);
  } catch (e) { /* noop */ }

  // ------------------------------------------------------------ muestreo ----
  function pctile(arr, p) {
    if (!arr || !arr.length) return 0;
    var a = arr.slice().sort(function (x, y) { return x - y; });
    var i = Math.floor((p / 100) * (a.length - 1));
    return a[i];
  }

  // v2: top-N de un mapa {clave: cuenta} como "canvas:210,document:12"
  function topN(map, n) {
    var arr = [];
    for (var k in map) arr.push([k, map[k]]);
    if (!arr.length) return '';
    arr.sort(function (a, b) { return b[1] - a[1]; });
    var r = [];
    for (var i = 0; i < arr.length && i < n; i++) r.push(arr[i][0] + ':' + arr[i][1]);
    return r.join(',');
  }

  function collectSample() {
    var winMs = perfNow() - st.winStart;
    var s = Math.round((perfNow() - st.t0) / 1000);

    // --- fps / gaps / peor segundo ---
    var fps = winMs > 0 ? Math.round(st.frames * 1000 / winMs) : 0;
    var keys = [];
    var k;
    for (k in st.secMap) keys.push(parseInt(k, 10));
    var f1 = fps;
    if (keys.length >= 3) {
      keys.sort(function (a, b) { return a - b; });
      var counts = [];
      for (var i = 1; i < keys.length - 1; i++) counts.push(st.secMap[keys[i]]);
      if (counts.length) f1 = Math.min.apply(null, counts);
    }

    // --- heap JS ---
    var hu = -1, ht = -1, hl = -1;
    try {
      var pm = performance.memory;
      if (pm && pm.usedJSHeapSize) {
        hu = +(pm.usedJSHeapSize / 1048576).toFixed(1);
        ht = +(pm.totalJSHeapSize / 1048576).toFixed(1);
        hl = +(pm.jsHeapSizeLimit / 1048576).toFixed(1);
        if (st.prevHu > 0 && (st.prevHu - hu) > 3) st.gcWin++; // caida brusca = GC mayor
        st.prevHu = hu;
      }
    } catch (e9) { /* performance.memory no disponible */ }

    // --- DOM / canvas ---
    var dom = -1, cvn = 0, cvmb = 0, cvr = 0;
    try {
      dom = document.getElementsByTagName('*').length;
      var cs = document.querySelectorAll('canvas');
      var sig = [];
      var px = 0;
      for (var j = 0; j < cs.length; j++) {
        var c = cs[j];
        sig.push(c.width + 'x' + c.height);
        if (c.width > 0 && c.height > 0) { cvn++; px += c.width * c.height; }
      }
      cvmb = +(px * 4 / 1048576).toFixed(1);
      var sg = sig.join(',');
      if (st.cvSig !== null && sg !== st.cvSig) cvr = 1;
      st.cvSig = sg;
    } catch (e10) { /* noop */ }

    // --- wasm seguido ---
    var wmb = 0;
    for (var w = 0; w < st.wasmList.length; w++) {
      try { if (st.wasmList[w].m.buffer) wmb += st.wasmList[w].m.buffer.byteLength; } catch (e11) { /* noop */ }
    }

    var med = -1, res = -1, pf = null;
    try { med = document.querySelectorAll('audio,video').length; } catch (e12) { /* noop */ }
    try { res = performance.getEntriesByType('resource').length; } catch (e13) { /* noop */ }
    try {
      var h = window.__ffta2Patch && window.__ffta2Patch.fps;
      if (h && h.length) pf = h[h.length - 1];
    } catch (e14) { /* noop */ }

    var sample = {
      s: s, ms: Math.round(winMs),
      fps: fps, f1: f1,
      gp95: Math.round(pctile(st.gaps, 95)), gmax: Math.round(st.gaps.length ? Math.max.apply(null, st.gaps) : 0),
      rn: st.rafN, rms: +st.rafMs.toFixed(1), rmx: +st.rafMax.toFixed(1),
      lt: st.ltN, ltm: Math.round(st.ltMs), ltx: Math.round(st.ltMax),
      hu: hu, ht: ht, hl: hl, gc: st.gcWin,
      dom: dom, cvn: cvn, cvmb: cvmb, cvr: cvr,
      ts: st.tSet, ti: st.tIv,
      la: st.lsnAdd, lr: st.lsnRem, ln: (st.lsnAdd - st.lsnRem),
      // ---- v2: atribucion ----
      law: 0, ltg: topN(st.lsnTgt, 3).slice(0, 60), lte: topN(st.lsnTyp, 3).slice(0, 60),
      tc: st.glc.t[0], td: st.glc.t[1], tl: st.glc.t[0] - st.glc.t[1],
      fc: st.glc.f[0], fd: st.glc.f[1], fl: st.glc.f[0] - st.glc.f[1],
      rc: st.glc.r[0], rd: st.glc.r[1], rl: st.glc.r[0] - st.glc.r[1],
      bc: st.glc.b[0], bd: st.glc.b[1], bl: st.glc.b[0] - st.glc.b[1],
      pc: st.glc.p[0], pd: st.glc.p[1], pl: st.glc.p[0] - st.glc.p[1],
      sc: st.glc.s[0], sd: st.glc.s[1], sl: st.glc.s[0] - st.glc.s[1],
      vc: st.glc.v[0], vd: st.glc.v[1], vl: st.glc.v[0] - st.glc.v[1],
      tx: st.txN, txb: +(st.txB / 1048576).toFixed(1),
      tsx: st.tsxN, tsxb: +(st.tsxB / 1048576).toFixed(1), tst: st.tstN,
      ct: st.ctN, ctb: +(st.ctB / 1048576).toFixed(1),
      t3: st.t3N, t3b: +(st.t3B / 1048576).toFixed(1),
      g2: st.g2, osc: st.osc,
      // ---- fin v2 ----
      wmb: +(wmb / 1048576).toFixed(1), wg: Math.round(st.wasmGrowWin / 1024),
      ib: st.ib, ab: st.absn, ac: st.acN, gl: st.glN,
      wsn: st.wsN, wso: (typeof st.wsOpenFn === 'function') ? st.wsOpenFn() : -1,
      med: med, res: res,
      vis: (typeof document !== 'undefined' && document.visibilityState) ? document.visibilityState : '',
      evs: st.evs.slice(0, 8)
    };
    for (var lk in st.lsnTgt) { sample.law += st.lsnTgt[lk]; }
    if (!sample.ltg) { delete sample.ltg; }
    if (!sample.lte) { delete sample.lte; }
    if (pf !== null) sample.pf = pf;
    pushOut(sample);

    // --- reset del window ---
    st.frames = 0; st.gaps = []; st.secMap = {};
    st.rafN = 0; st.rafMs = 0; st.rafMax = 0;
    st.ltN = 0; st.ltMs = 0; st.ltMax = 0;
    st.gcWin = 0; st.wasmGrowWin = 0; st.evs = [];
    st.lsnTgt = {}; st.lsnTyp = {};                  // v2
    st.txN = 0; st.txB = 0; st.tsxN = 0; st.tsxB = 0; st.tstN = 0; // v2
    st.ctN = 0; st.ctB = 0; st.t3N = 0; st.t3B = 0; // v2.1
    st.winStart = perfNow();

    if (window.__ffta2Metrics && window.__ffta2Metrics.running) {
      sched(collectSample, SAMPLE_MS);
    }
  }

  // ------------------------------------------------------------- API --------
  window.__ffta2Metrics = {
    running: true,
    v: VERSION,
    sampleMs: SAMPLE_MS,
    drain: function () { var b = buffer; buffer = []; return b; },
    mark: function (label) { pushOut({ type: 'ev', ev: 'mark', label: String(label).slice(0, 80) }); return true; },
    stop: function () {
      this.running = false;
      try { delete window.__ffta2MetricsRAFPatched; } catch (e15) { /* noop */ }
    }
  };

  // primera muestra rapida (a los 2s) para confirmar que el canal vive,
  // luego el ritmo normal.
  sched(collectSample, Math.min(2000, SAMPLE_MS));

  // --------------------------------------------------------- foto inicial ---
  var env = {
    v: VERSION,
    sampleMs: SAMPLE_MS,
    at: nowMs(),
    href: (typeof location !== 'undefined') ? String(location.href).slice(0, 120) : '',
    dpr: (window.devicePixelRatio !== undefined) ? window.devicePixelRatio : -1,
    inner: window.innerWidth + 'x' + window.innerHeight,
    screen: (window.screen ? (window.screen.width + 'x' + window.screen.height) : ''),
    threads: (navigator && navigator.hardwareConcurrency) ? navigator.hardwareConcurrency : -1,
    devMem: (navigator && navigator.deviceMemory) ? navigator.deviceMemory : -1,
    patchV: (window.__ffta2Patch && window.__ffta2Patch.v) ? window.__ffta2Patch.v : null,
    patchFpsLen: (window.__ffta2Patch && window.__ffta2Patch.fps) ? window.__ffta2Patch.fps.length : 0,
    canvasCheck: (window.__ffta2Patch && window.__ffta2Patch.canvasCheck)
      ? String(window.__ffta2Patch.canvasCheck()).slice(0, 200) : null,
    rafOK: rafOK,
    glProto: glProtoOK,   // v2: prototipos WebGL parcheados (creacion de objetos contada)
    wasmOK: wasmOK,
    heapOK: (function () { try { return !!(performance.memory && performance.memory.usedJSHeapSize); } catch (e16) { return false; } })()
  };
  return env;
})
