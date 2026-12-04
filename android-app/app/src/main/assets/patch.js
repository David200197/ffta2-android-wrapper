// patch.js — inyectado por la app Android (PatchWebViewClient) en ffta2.dev
// ANTES de que cargue el bundle del juego. Sirve para:
//   1) Derribar la puerta "Play on a PC" (matchMedia pointer:coarse -> false).
//   2) Forzar un viewport de escritorio (1280px) escalado al movil en vertical.
// Itera este archivo desde tu PC: edit -> dev.bat run.
//
// Los logs se ven en:
//   - chrome://inspect  (con el movil por USB, WebView debugging activo)
//   - adb logcat -s chromium:I   (o "dev.bat logs-all chromium")

(() => {
  'use strict';

  const VERSION = '3.0.1';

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
  // Ancho del "monitor" simulado en px CSS. 1280 = justo por encima del
  // breakpoint desktop del juego (80rem = 1280px). Si el layout te queda
  // demasiado pequeno en vertical, baja a 1024; si quieres mas escritorio,
  // sube a 1366/1440 (mas pequeno en pantalla).
  const DESKTOP_WIDTH = 1280;
  const MIN_SCALE = 0.1;
  const MAX_SCALE = 4;

  // ===== 1) Parche de matchMedia (puerta + UX escritorio) ===================
  const realMatchMedia = window.matchMedia.bind(window);
  const reCoarse = /\(\s*pointer\s*:\s*coarse\s*\)/i;
  const reFine = /\(\s*pointer\s*:\s*fine\s*\)/i;
  let mmCalls = 0;

  window.matchMedia = function (query) {
    mmCalls++;
    const mql = realMatchMedia(query);
    if (reCoarse.test(query) || reFine.test(query)) {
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

  // ===== 2) Viewport de escritorio (monitor a escala pequena) ===============
  function deviceWidthNow() {
    const s = window.screen || {};
    const w = s.width || 0, h = s.height || 0;
    if (!w) return window.innerWidth || 390;
    const portrait = (w < h) || (window.matchMedia && window.matchMedia('(orientation: portrait)').matches);
    return portrait ? Math.min(w, h) : Math.max(w, h);
  }

  let guard = false;
  let metaObs = null;

  function buildContent() {
    const devW = deviceWidthNow();
    const scale = Math.max(MIN_SCALE, Math.min(MAX_SCALE, devW / DESKTOP_WIDTH));
    return `width=${DESKTOP_WIDTH}, initial-scale=${scale.toFixed(4)}, minimum-scale=${MIN_SCALE}, maximum-scale=${MAX_SCALE}, user-scalable=yes, viewport-fit=cover`;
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
    const bodyText = (document.body && document.body.innerText) || '';
    if (/play on a pc/i.test(bodyText)) {
      warn('!!! DETECTADO "Play on a PC" en el DOM — el parche NO esta surtiendo efecto');
    } else {
      log('OK: no se detecta "Play on a PC" en el DOM');
    }
    log('=== patch.js FINALIZADO ===');
  }, 3000);

  log('patch.js cargado: pointer=fine, viewport=' + DESKTOP_WIDTH + 'px');
})();