// patch.js — inyectado por la app Android (PatchWebViewClient) en ffta2.dev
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
// Los logs se ven en:
//   - chrome://inspect  (con el movil por USB, WebView debugging activo)
//   - adb logcat -s chromium:I   (o "dev.bat logs-all chromium")

(() => {
  'use strict';

  const VERSION = '4.1.0';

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
    DESKTOP_WIDTH: 1280,   // solo con LAYOUT='desktop'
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
    // 1.5 recorta la carga ~3.5x casi sin perdida visible (es pixel-art con
    // image-rendering pixelated). Si aun caen los FPS prueba 1.0; para volver
    // al comportamiento original pon 0 (sin tope).
    MAX_DPR: 1.5,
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
  const CSS_FIX = { sheets: 0, rules: 0, scans: 0, ms: 0 };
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

  if (cssActive) {
    // <link rel=stylesheet> (incluidos los que el bundle anade luego al cargar
    // chunks perezosos): el evento load no burbujea, pero si se captura.
    window.addEventListener('load', (e) => {
      const t = e.target;
      if (t && t.tagName === 'LINK' && t.sheet) fixSheet(t.sheet);
    }, true);
    // <style> inline anadidos a <head>
    new MutationObserver((muts) => {
      for (const m of muts) for (const n of m.addedNodes) {
        if (n.nodeType === 1 && n.tagName === 'STYLE' && n.sheet) fixSheet(n.sheet);
      }
    }).observe(document.head || document.documentElement, { childList: true });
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
  findObs.observe(document.documentElement, { childList: true, subtree: true });

  let rt;
  const schedule = () => { clearTimeout(rt); rt = setTimeout(applyViewport, 120); };
  window.addEventListener('orientationchange', schedule);
  window.addEventListener('resize', schedule);

  // ===== 3) Verificacion diferida: ¿aparecio "Play on a PC"? ================
  const startedAt = Date.now();
  setTimeout(() => {
    const vp = document.querySelector('meta[name="viewport"]');
    log('--- estado a los ' + (Date.now() - startedAt) + 'ms ---');
    log('matchMedia() interceptadas:', mmCalls);
    log('viewport actual:', vp ? vp.getAttribute('content') : '(sin meta viewport)');
    log('inner:', window.innerWidth + 'x' + window.innerHeight,
        '| dpr visto por el juego:', window.devicePixelRatio);
    if (cssActive) {
      scanAllSheets();
      const st = cssStatus();
      log('CSS: hojas=' + CSS_FIX.sheets + ' reglas @media reescritas=' + CSS_FIX.rules +
          ' (' + CSS_FIX.ms.toFixed(1) + 'ms) | pointer:coarse restantes=' + st.left + ' (esperado 0)');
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

  log('patch.js cargado: layout=' + CONFIG.LAYOUT +
      ', css=' + (cssActive ? 'desktop' : 'nativo') + ', pointer=fine, zoom=' + (CONFIG.LOCK_ZOOM ? 'bloqueado' : 'libre') +
      ', dpr<=' + (CONFIG.MAX_DPR || 'real'));
})();