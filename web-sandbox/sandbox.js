#!/usr/bin/env node
'use strict';

/**
 * web-sandbox/sandbox.js
 *
 * Replica en Playwright lo que hace PatchWebViewClient.kt en la app Android:
 *   1. Intercepta SOLO el documento HTML principal de ffta2.dev (GET, main frame).
 *   2. Le inyecta <script>patch.js</script> justo despues de <head>.
 *   3. Todo lo demas (JS/CSS/WS/OAuth) va directo a la red, sin tocar.
 *   4. Red de seguridad en 'load': si window.__ffta2Patch no existe, se
 *      ejecuta el parche tarde (igual que onPageFinished en Kotlin).
 *
 * El patch se lee de ../android-app/app/src/main/assets/patch.js y se relee
 * en CADA navegacion, asi que editas, guardas y se recarga solo (modo watch).
 *
 * Por defecto usa el Chrome instalado en el sistema (channel: 'chrome').
 * Se puede cambiar con la variable de entorno PW_CHANNEL:
 *   PW_CHANNEL=chrome    -> Chrome del sistema (defecto)
 *   PW_CHANNEL=msedge    -> Edge del sistema
 *   PW_CHANNEL=chromium  -> Chromium empaquetado por Playwright
 *   PW_CHANNEL=          -> Chromium empaquetado (sin channel)
 *
 * MODO TELEFONO (--phone): en vez de abrir Chrome de escritorio, abre el
 * Chrome REAL del telefono Android conectado por USB (adb + Chrome DevTools Protocol,
 * via adb). Misma interceptacion/inyeccion de patch.js; la pantalla, el DPR y
 * el rendimiento son los del telefono (los flags de dispositivo se ignoran).
 * Requisitos: adb en el PATH, Depuracion USB activada y autorizada, y Chrome
 * (com.android.chrome) instalado en el telefono. Ojo: es Chrome, no el WebView
 * de la app; para medir fielmente el WebView usa la app + `dev.bat metrics`.
 *
 * Uso:  node sandbox.js [opciones]      (ver --help)
 */

const fs = require('fs');
const path = require('path');
const os = require('os');
const readline = require('readline');
const { parseArgs } = require('util');

const ROOT = __dirname;
const DEFAULT_PATCH = path.resolve(ROOT, '..', 'android-app', 'app', 'src', 'main', 'assets', 'patch.js');
const DEFAULT_URL = 'https://ffta2.dev/';
const OUT_DIR = path.join(ROOT, 'out');
const PROFILE_DIR = path.join(ROOT, '.profile');

// Mismo UA que PatchWebViewClient.DESKTOP_UA
const DESKTOP_UA =
  'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 ' +
  '(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36';

// Mismo fallback minimo que PatchWebViewClient.MINIMAL_FALLBACK
const MINIMAL_FALLBACK =
  "(function(){window.__ffta2Patch={v:'fallback',at:Date.now()};" +
  'var r=window.matchMedia.bind(window);' +
  'window.matchMedia=function(q){var m=r(q);' +
  'if(/\\(\\s*pointer\\s*:\\s*coarse\\s*\\)/.test(q))' +
  "try{Object.defineProperty(m,'matches',{get:function(){return /(\\(\\s*pointer\\s*:\\s*fine\\s*\\))/.test(q)},configurable:true})}catch(e){}" +
  "return m};console.warn('[ffta2-wrapper] patch.js no encontrado; fallback minimo')})();";

// Pantallas en vertical (w < h). Por defecto se usan en horizontal porque
// el AndroidManifest fuerza sensorLandscape.
const DEVICES = {
  pixel7: { w: 412, h: 915, dpr: 2.625 },
  s23: { w: 360, h: 780, dpr: 3 },
  small: { w: 360, h: 640, dpr: 2 },
  tablet: { w: 800, h: 1280, dpr: 2 },
};

// ---------------------------------------------------------------- utilidades

const c = {
  dim: (s) => `\x1b[2m${s}\x1b[0m`,
  red: (s) => `\x1b[31m${s}\x1b[0m`,
  green: (s) => `\x1b[32m${s}\x1b[0m`,
  yellow: (s) => `\x1b[33m${s}\x1b[0m`,
  blue: (s) => `\x1b[34m${s}\x1b[0m`,
  cyan: (s) => `\x1b[36m${s}\x1b[0m`,
};

const stamp = () => new Date().toISOString().replace(/[:.]/g, '-').replace('T', '_').slice(0, 19);

/** Inyecta el patch tras <head> (o al principio si no hay). Pura, testeable. */
function injectPatch(html, patch) {
  const inject = `<script>\n${patch}\n</script>`;
  // (?=[\s>]) evita casar <header>; sin /g solo se toca el primer <head>.
  const headRe = /<head(?=[\s>])[^>]*>/i;
  if (headRe.test(html)) {
    return { html: html.replace(headRe, (m) => m + inject), mode: 'head' };
  }
  return { html: inject + html, mode: 'prepend' };
}

/** Rechaza si la promesa no termina a tiempo (el modo --phone puede colgarse). */
function withTimeout(p, ms, label) {
  let t;
  return Promise.race([
    p,
    new Promise((_, rej) => { t = setTimeout(() => rej(new Error(`timeout ${ms}ms en ${label}`)), ms); }),
  ]).finally(() => clearTimeout(t));
}

function readPatch(file) {
  try {
    return fs.readFileSync(file, 'utf8');
  } catch (e) {
    console.log(c.red(`✖ no se pudo leer ${file}, uso fallback minimo`));
    return MINIMAL_FALLBACK;
  }
}

const HELP = `
web-sandbox — ffta2.dev + patch.js en Chromium (Playwright), como la app Android

Uso:  node sandbox.js [opciones]      (o: npm start -- [opciones])

Pagina / parche
  --url <url>        Pagina a abrir                         (def: ${DEFAULT_URL})
  --patch <archivo>  patch.js a inyectar                    (def: ../android-app/.../assets/patch.js)
  --no-patch         No inyectar nada (ver el sitio "crudo", para comparar)
  --no-watch         No recargar al guardar patch.js

Dispositivo simulado
  --device <nombre>  ${Object.keys(DEVICES).join(' | ')}         (def: pixel7)
  --portrait         Vertical (def: horizontal, como sensorLandscape)
  --width <px> --height <px> --dpr <n>   Sobrescriben el dispositivo

Telefono real (Android por USB, Chrome del telefono)
  --phone            Abre el navegador en el telefono en vez de en el PC
  --serial <id>      Serie del dispositivo si hay varios (adb devices)
  --pkg <paquete>    Navegador del telefono                 (def: com.android.chrome)
  --cdp-port <n>     Puerto local para adb forward          (def: 9222)
  --socket <nombre>  Socket DevTools del navegador          (def: chrome_devtools_remote)
                     (ignora --device/--portrait/--width/--height/--dpr/--fresh/--headless)

Ejecucion
  --shot             Modo no interactivo: carga, informa, captura y sale
                     (headless; exit code 2 si aparece "Play on a PC")
  --wait <ms>        Espera antes del informe/captura         (def: 4000)
  --headless         Sin ventana
  --fresh            Perfil temporal (def: perfil persistente en .profile/,
                     conserva la sesion de Discord entre ejecuciones)
  --sw               Permitir service workers (def: bloqueados para que la
                     interceptacion sea determinista)
  --quiet            Solo logs del parche, warnings y errores
  -h, --help         Esta ayuda

Navegador
  Por defecto usa el Chrome del sistema (channel 'chrome').
  Override con PW_CHANNEL:
    PW_CHANNEL=chrome    Chrome del sistema (defecto)
    PW_CHANNEL=msedge    Edge del sistema
    PW_CHANNEL=chromium  Chromium empaquetado por Playwright
    PW_CHANNEL=          Chromium empaquetado (sin channel)

Teclas en modo interactivo:  r recargar · s captura · i informe · q salir
`;

// ---------------------------------------------------------------------- main

async function main() {
  const { chromium } = require('playwright');

  let o;
  try {
    ({ values: o } = parseArgs({
      options: {
        url: { type: 'string', default: DEFAULT_URL },
        patch: { type: 'string', default: DEFAULT_PATCH },
        'no-patch': { type: 'boolean', default: false },
        'no-watch': { type: 'boolean', default: false },
        device: { type: 'string', default: 'pixel7' },
        portrait: { type: 'boolean', default: false },
        width: { type: 'string' },
        height: { type: 'string' },
        dpr: { type: 'string' },
        shot: { type: 'boolean', default: false },
        wait: { type: 'string', default: '4000' },
        headless: { type: 'boolean', default: false },
        fresh: { type: 'boolean', default: false },
        phone: { type: 'boolean', default: false },
        serial: { type: 'string' },
        pkg: { type: 'string', default: 'com.android.chrome' },
        'cdp-port': { type: 'string', default: '9222' },
        socket: { type: 'string' },
        sw: { type: 'boolean', default: false },
        quiet: { type: 'boolean', default: false },
        help: { type: 'boolean', short: 'h', default: false },
      },
    }));
  } catch (e) {
    console.error(c.red(e.message));
    console.log(HELP);
    process.exit(1);
  }
  if (o.help) return console.log(HELP);

  const dev = DEVICES[o.device];
  if (!dev) {
    console.error(c.red(`Dispositivo desconocido: ${o.device}. Opciones: ${Object.keys(DEVICES).join(', ')}`));
    process.exit(1);
  }
  const width = Number(o.width) || (o.portrait ? dev.w : dev.h);
  const height = Number(o.height) || (o.portrait ? dev.h : dev.w);
  const dpr = Number(o.dpr) || dev.dpr;
  const patchFile = path.resolve(o.patch);
  const headless = !o.phone && (o.headless || o.shot);
  const waitMs = Number(o.wait) || 0;

  // Hosts cuyo HTML principal se parchea: ffta2.dev (+subdominios) y el host de --url
  // (esto ultimo permite probar contra una pagina local de prueba).
  const extraHost = (() => { try { return new URL(o.url).hostname; } catch { return null; } })();
  const isTargetHost = (h) =>
    !!h && (h === 'ffta2.dev' || h.endsWith('.ffta2.dev') || h === extraHost);

  fs.mkdirSync(OUT_DIR, { recursive: true });

  // Canal de navegador: 'chrome' por defecto (Chrome del sistema), override con PW_CHANNEL.
  //   PW_CHANNEL=chrome    -> Chrome del sistema (defecto)
  //   PW_CHANNEL=msedge    -> Edge del sistema
  //   PW_CHANNEL=chromium  -> Chromium empaquetado
  //   PW_CHANNEL=""        -> sin channel (Chromium empaquetado)
  const channel = (process.env.PW_CHANNEL ?? 'chrome').trim();
  const launchOpts = { headless };
  if (channel) launchOpts.channel = channel;

  console.log(c.cyan('web-sandbox'));
  console.log(`  url      ${o.url}`);
  console.log(`  patch    ${o['no-patch'] ? c.yellow('(desactivado)') : patchFile}`);
  if (o.phone) {
    console.log(`  pantalla ${c.yellow('(la real del telefono)')}`);
    console.log(`  chrome   ${o.pkg} en el telefono (adb + CDP)${o.serial ? ` · serie ${o.serial}` : ''}`);
    console.log(`  modo     ${o.shot ? 'shot' : 'interactivo'} · telefono por USB\n`);
  } else {
    console.log(`  pantalla ${width}x${height} @${dpr}x ${o.portrait ? 'vertical' : 'horizontal'} (${o.device})`);
    console.log(`  chrome   ${channel ? channel : '(Chromium empaquetado)'}`);
    console.log(`  modo     ${o.shot ? 'shot' : headless ? 'headless' : 'interactivo'}${o.fresh ? ' · perfil temporal' : ' · perfil .profile/'}\n`);
  }

  // ---- contexto del navegador (equivalente a los WebSettings de MainActivity)
  const ctxOpts = {
    userAgent: DESKTOP_UA,
    viewport: { width, height },
    screen: { width, height },
    deviceScaleFactor: dpr,
    isMobile: true, // respeta <meta viewport>, como un WebView
    hasTouch: true, // => (pointer: coarse) real, justo lo que el parche debe esconder
    serviceWorkers: o.sw ? 'allow' : 'block',
  };

  let browser = null;
  let context;
  let phoneCleanup = null;
  if (o.phone) {
    // Telefono real por adb + Chrome DevTools Protocol (mas fiable que _android
    // de Playwright, que se colgaba en launchBrowser). Pasos:
    //   1) adb start-server / adb devices      2) abrir Chrome en el telefono
    //   3) adb forward tcp:PORT -> socket devtools  4) chromium.connectOverCDP
    const { execFileSync } = require('child_process');
    const port = Number(o['cdp-port']) || 9222;
    const adb = (args, timeout = 20000) =>
      execFileSync('adb', args, { encoding: 'utf8', timeout, stdio: ['ignore', 'pipe', 'pipe'] });
    const step0 = (m) => console.log(c.dim(`· ${m}`));
    const die = (m, hint) => {
      console.error(c.red(`✖ ${m}`));
      if (hint) console.error(c.yellow(`  ${hint}`));
      process.exit(1);
    };

    try { adb(['start-server']); } catch (e) {
      die('no se pudo ejecutar `adb start-server`.', 'Instala Android platform-tools y ponlo en el PATH (comprueba: adb version).');
    }
    let serials = [];
    try {
      serials = adb(['devices']).split(/\r?\n/).slice(1)
        .map((l) => l.trim().split(/\s+/)).filter((a) => a[1] === 'device').map((a) => a[0]);
    } catch (e) { die(`adb devices fallo: ${e.message}`); }
    if (o.serial) serials = serials.filter((x) => x === o.serial);
    if (!serials.length) die('no hay ningun telefono Android conectado/autorizado.', 'Activa Depuracion USB, acepta el dialogo de autorizacion y revisa: adb devices');
    const serial = serials[0];
    if (serials.length > 1) console.log(c.yellow(`⚠ varios dispositivos; uso ${serial} (elige con --serial)`));
    const A = (args, t) => adb(['-s', serial, ...args], t);
    let model = '';
    try { model = A(['shell', 'getprop', 'ro.product.model']).trim(); } catch {}
    console.log(c.green(`📱 ${model || 'telefono'} (${serial})`));

    // 2) abrir el navegador del telefono (si ya esta abierto, solo lo trae al frente)
    step0(`abriendo ${o.pkg} en el telefono…`);
    try {
      A(['shell', 'am', 'start', '-a', 'android.intent.action.VIEW', '-d', 'about:blank', '-p', o.pkg]);
    } catch (e) { die(`no se pudo abrir ${o.pkg}: ${e.message.split('\n')[0]}`, 'Comprueba que el paquete esta instalado (adb shell pm list packages | findstr chrome).'); }

    // 3) reenviar el socket de DevTools del navegador
    const sock = o.socket || 'chrome_devtools_remote';
    step0(`adb forward tcp:${port} -> localabstract:${sock}`);
    try { A(['forward', `tcp:${port}`, `localabstract:${sock}`]); } catch (e) {
      die(`adb forward fallo: ${e.message.split('\n')[0]}`, `¿Puerto ${port} ocupado? Prueba --cdp-port 9333`);
    }
    phoneCleanup = () => { try { A(['forward', '--remove', `tcp:${port}`]); } catch {} };

    // esperar a que DevTools responda
    let ok = false, lastErr = '';
    for (let k = 0; k < 20 && !ok; k++) {
      try {
        const r = await fetch(`http://127.0.0.1:${port}/json/version`, { signal: AbortSignal.timeout(2000) });
        if (r.ok) { ok = true; const v = await r.json(); step0(`DevTools OK: ${v.Browser || '?'}`); }
      } catch (e) { lastErr = e.message; await new Promise((r) => setTimeout(r, 500)); }
    }
    if (!ok) {
      phoneCleanup();
      die(`DevTools del telefono no responde (${lastErr}).`,
        'Abre Chrome en el telefono, comprueba que la Depuracion USB esta activa y que no usas otro Chrome distinto (o usa --socket).');
    }

    // 4) conectar Playwright
    step0('conectando Playwright por CDP…');
    try {
      browser = await withTimeout(chromium.connectOverCDP(`http://127.0.0.1:${port}`), 30000, 'connectOverCDP');
    } catch (e) {
      phoneCleanup();
      die(`connectOverCDP fallo: ${e.message}`);
    }
    context = browser.contexts()[0];
    if (!context) { phoneCleanup(); die('Chrome no expuso ningun contexto por CDP.'); }
    step0('conectado');
  } else if (o.fresh) {
    browser = await chromium.launch(launchOpts);
    context = await browser.newContext(ctxOpts);
  } else {
    context = await chromium.launchPersistentContext(PROFILE_DIR, { ...ctxOpts, ...launchOpts });
  }

  // ---- CAPA 1: interceptar el HTML principal e inyectar patch.js
  const stats = { intercepted: 0, skipped: 0 };

  const routeHandler = async (route) => {
    {
      const req = route.request();
      const isMainDoc =
        req.isNavigationRequest() && req.frame().parentFrame() === null && req.resourceType() === 'document';
      if (!isMainDoc) return route.continue();

      if (req.method().toUpperCase() !== 'GET') {
        console.log(c.dim(`▶ NO interceptar (metodo ${req.method()}): ${req.url()}`));
        return route.continue();
      }
      if (o['no-patch']) return route.continue();

      try {
        // maxRedirects:0 -> un 302 (p.ej. hacia Discord) se devuelve tal cual al
        // navegador, en vez de servir el HTML del destino bajo la URL original.
        const resp = await route.fetch({ maxRedirects: 0 });
        const ct = resp.headers()['content-type'] || '';
        if (!resp.ok() || !/text\/html/i.test(ct)) {
          stats.skipped++;
          console.log(c.dim(`◀ sin tocar (${resp.status()}, ${ct || 'sin content-type'}): ${req.url()}`));
          return route.fulfill({ response: resp });
        }

        const original = await resp.text();
        const patch = readPatch(patchFile);
        const { html, mode } = injectPatch(original, patch);

        // Como WebResourceResponse en Android, el CSP original no se reenvia
        // (si no, bloquearia el <script> inline inyectado).
        const headers = { ...resp.headers() };
        for (const h of ['content-length', 'content-encoding', 'transfer-encoding',
          'content-security-policy', 'content-security-policy-report-only']) delete headers[h];
        headers['content-type'] = 'text/html; charset=utf-8';

        stats.intercepted++;
        console.log(c.green(`◀ HTML parcheado (${mode}): ${req.url()}  [${original.length} -> ${html.length} chars, patch ${patch.length}]`));
        return route.fulfill({ status: resp.status(), headers, body: html });
      } catch (e) {
        console.log(c.red(`✖ intercept FALLO, cae al original: ${e.message}`));
        return route.continue().catch(() => {});
      }
    }
  };

  let useWatchReload = true;
  const step = (m) => console.log(c.dim(`· ${m}`));
  if (o.phone) {
    step('modo telefono: patch.js se inyecta por CDP (Page.addScriptToEvaluateOnNewDocument), sin interceptar red');
  } else try {
    step('instalando interceptacion de red (context.route)…');
    await withTimeout(
      context.route((url) => isTargetHost(url.hostname), routeHandler),
      o.phone ? 15000 : 60000,
      'context.route'
    );
    step('interceptacion lista');
  } catch (e) {
    if (!o.phone) throw e;
    console.log(c.yellow(`⚠ ${e.message}. Plan B: inyecto patch.js con addInitScript (sin interceptar red).`));
    if (!o['no-patch']) {
      const guard = "if (!/(^|\\.)ffta2\\.dev$/.test(location.hostname) || window.top !== window) return;";
      await withTimeout(
        context.addInitScript({ content: `(function(){${guard}\n${readPatch(patchFile)}\n})();` }),
        15000,
        'addInitScript'
      ).catch((e2) => console.log(c.red(`✖ addInitScript: ${e2.message}`)));
      useWatchReload = false;
      console.log(c.dim('  (plan B: el patch se lee UNA vez; si lo editas, reinicia el sandbox)'));
    }
  }

  // ---- logs de la pagina + CAPA 2 (inyeccion tardia)
  const clean = (s) => s.replace(/%c/g, '').replace(/color:#3fa9ff;font-weight:bold\s?/g, '');

  const wired = new WeakSet();
  function wire(page) {
    if (wired.has(page)) return;
    wired.add(page);
    page.on('console', (m) => {
      const text = clean(m.text());
      const isPatch = text.includes('[ffta2-wrapper]');
      if (o.quiet && !isPatch && !['warning', 'error'].includes(m.type())) return;
      const tag = `[${m.type()}]`;
      const line = `${tag} ${text}`;
      if (m.type() === 'error') console.log(c.red(line));
      else if (m.type() === 'warning') console.log(c.yellow(line));
      else if (isPatch) console.log(c.blue(line));
      else console.log(c.dim(line));
    });
    page.on('pageerror', (e) => console.log(c.red(`[pageerror] ${e.message}`)));
    page.on('requestfailed', (r) => {
      const err = r.failure()?.errorText || '';
      if (err.includes('ERR_ABORTED')) return; // ruido normal de navegaciones
      console.log(c.red(`[requestfailed] ${r.method()} ${r.url()} — ${err}`));
    });
    page.on('framenavigated', (f) => {
      if (f === page.mainFrame() && !o.quiet) console.log(c.dim(`→ navego a ${f.url()}`));
    });

    page.on('load', async () => {
      if (o['no-patch']) return;
      let host = '';
      try { host = new URL(page.url()).hostname; } catch { return; }
      if (!isTargetHost(host)) return;
      const present = await page.evaluate(() => !!window.__ffta2Patch).catch(() => true);
      if (present) return;
      const js = `(() => { (function(){\n${readPatch(patchFile)}\n})(); return 'late-injected'; })()`;
      const r = await page.evaluate(js).catch((e) => `error: ${e.message}`);
      console.log(c.yellow(`⚠ patch no estaba presente tras la carga (${r}). Se re-inyecto tarde.`));
    });
  }

  context.on('page', wire);
  step('obteniendo pestana…');
  let page = context.pages()[0];
  if (!page) {
    try {
      page = await withTimeout(context.newPage(), 15000, 'newPage');
    } catch (e) {
      console.log(c.red(`✖ ${e.message}`));
      console.log(c.yellow('  No se pudo abrir pestana. Cierra Chrome en el telefono y reintenta.'));
      process.exit(1);
    }
  }
  step(`pestana lista (${page.url() || 'sin url'})`);
  // ---- telefono: UA de escritorio + patch.js como script de "documento nuevo"
  // (corre ANTES que cualquier script de la pagina, ignora la CSP y se aplica a
  // cada navegacion). Se guarda el id para poder reemplazarlo si editas patch.js.
  const phonePages = new Map(); // page -> { cdp, id }
  function phoneSource() {
    const guard = "if (!/(^|\\.)ffta2\\.dev$/.test(location.hostname) || window.top !== window) return;";
    return `(function(){${guard}\n${readPatch(patchFile)}\n})();`;
  }
  async function phoneInstall(pg) {
    let st = phonePages.get(pg);
    if (!st) {
      st = { cdp: await withTimeout(context.newCDPSession(pg), 10000, 'newCDPSession'), id: null };
      phonePages.set(pg, st);
      // Chrome solo aplica los scripts de "documento nuevo" si el dominio Page
      // esta habilitado en ESTA sesion CDP (el UA override no lo necesita, por
      // eso el UA funcionaba y el patch no).
      await st.cdp.send('Page.enable');
      await st.cdp.send('Network.setUserAgentOverride', { userAgent: DESKTOP_UA });
      pg.on('close', () => phonePages.delete(pg));
    }
    if (o['no-patch']) return;
    if (st.id) await st.cdp.send('Page.removeScriptToEvaluateOnNewDocument', { identifier: st.id }).catch(() => {});
    const r = await st.cdp.send('Page.addScriptToEvaluateOnNewDocument', { source: phoneSource() });
    st.id = r.identifier;
    step(`init script CDP registrado (id ${st.id})`);
  }
  if (o.phone) {
    try {
      await phoneInstall(page);
      step('user-agent de escritorio + patch.js (init script CDP) listos');
    } catch (e) { console.log(c.yellow(`⚠ no se pudo preparar la pestana del telefono: ${e.message}`)); }
    context.on('page', (pg) => phoneInstall(pg).catch((e) => console.log(c.yellow(`⚠ pestana nueva: ${e.message}`))));
  }
  context.pages().forEach(wire);
  wire(page);

  const active = () => context.pages().filter((p) => !p.isClosed()).slice(-1)[0] || page;

  // ---- acciones
  async function report(label = 'informe') {
    const p = active();
    const r = await p
      .evaluate(() => ({
        url: location.href,
        title: document.title,
        patch: window.__ffta2Patch || null,
        viewportMeta: document.querySelector('meta[name="viewport"]')?.content ?? null,
        innerSize: [innerWidth, innerHeight],
        screen: [screen.width, screen.height],
        dpr: devicePixelRatio,
        visualViewportScale: window.visualViewport ? window.visualViewport.scale : null,
        matchesCoarse: matchMedia('(pointer: coarse)').matches,
        matchesFine: matchMedia('(pointer: fine)').matches,
        playOnPc: /play on a pc/i.test((document.body && document.body.innerText) || ''),
      }))
      .catch((e) => ({ error: e.message }));
    console.log(c.cyan(`\n--- ${label} ---`));
    console.log(JSON.stringify(r, null, 2));
    if (r.playOnPc) console.log(c.red('!!! "Play on a PC" detectado en el DOM'));
    else if (!r.error) console.log(c.green('OK: no se detecta "Play on a PC"'));
    console.log();
    return r;
  }

  async function screenshot() {
    const file = path.join(OUT_DIR, `shot-${stamp()}.png`);
    await active().screenshot({ path: file });
    console.log(c.green(`📸 ${file}`));
    return file;
  }

  async function goto() {
    step(`navegando a ${o.url}…`);
    await page.goto(o.url, { waitUntil: 'domcontentloaded', timeout: 60000 }).catch((e) =>
      console.log(c.red(`✖ goto: ${e.message}`))
    );
  }

  let closing = false;
  async function shutdown(code = 0) {
    if (closing) return;
    closing = true;
    try { await context.close(); } catch {}
    try { if (browser) await browser.close(); } catch {}
    try { if (phoneCleanup) phoneCleanup(); } catch {}
    process.exit(code);
  }

  // ---- modo --shot (no interactivo)
  if (o.shot) {
    await goto();
    await page.waitForLoadState('load', { timeout: 30000 }).catch(() => {});
    await page.waitForTimeout(waitMs);
    const r = await report('estado');
    await screenshot();
    return shutdown(r.playOnPc ? 2 : 0);
  }

  // ---- modo interactivo
  context.on('close', () => shutdown(0));
  await goto();
  if (waitMs) {
    await page.waitForTimeout(waitMs);
    await report('estado inicial');
  }

  if (!o['no-watch'] && !o['no-patch'] && useWatchReload) {
    let t;
    fs.watch(path.dirname(patchFile), (ev, fname) => {
      if (fname !== path.basename(patchFile)) return;
      clearTimeout(t);
      t = setTimeout(async () => {
        console.log(c.cyan('↻ patch.js cambio, recargando…'));
        if (o.phone) for (const pg of [...phonePages.keys()]) await phoneInstall(pg).catch((e) => console.log(c.red(e.message)));
        await active().reload({ waitUntil: 'domcontentloaded' }).catch((e) => console.log(c.red(e.message)));
      }, 250);
    });
    console.log(c.dim(`👀 vigilando ${patchFile}`));
  }

  console.log(c.dim('Teclas: r recargar · s captura · i informe · q salir\n'));
  if (process.stdin.isTTY) {
    readline.emitKeypressEvents(process.stdin);
    process.stdin.setRawMode(true);
    process.stdin.on('keypress', async (_, key) => {
      if (!key) return;
      if (key.ctrl && key.name === 'c') return shutdown(0);
      if (key.name === 'q') return shutdown(0);
      if (key.name === 'r') {
        console.log(c.cyan('↻ recargando…'));
        return active().reload({ waitUntil: 'domcontentloaded' }).catch((e) => console.log(c.red(e.message)));
      }
      if (key.name === 's') return screenshot().catch((e) => console.log(c.red(e.message)));
      if (key.name === 'i') return report().catch((e) => console.log(c.red(e.message)));
    });
  }
  process.on('SIGINT', () => shutdown(0));
}

module.exports = { injectPatch, DESKTOP_UA };

if (require.main === module) {
  main().catch((e) => {
    console.error(c.red(e.stack || e.message));
    process.exit(1);
  });
}