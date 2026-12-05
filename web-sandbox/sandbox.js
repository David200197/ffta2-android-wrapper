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
  const headless = o.headless || o.shot;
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
  console.log(`  pantalla ${width}x${height} @${dpr}x ${o.portrait ? 'vertical' : 'horizontal'} (${o.device})`);
  console.log(`  chrome   ${channel ? channel : '(Chromium empaquetado)'}`);
  console.log(`  modo     ${o.shot ? 'shot' : headless ? 'headless' : 'interactivo'}${o.fresh ? ' · perfil temporal' : ' · perfil .profile/'}\n`);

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
  if (o.fresh) {
    browser = await chromium.launch(launchOpts);
    context = await browser.newContext(ctxOpts);
  } else {
    context = await chromium.launchPersistentContext(PROFILE_DIR, { ...ctxOpts, ...launchOpts });
  }

  // ---- CAPA 1: interceptar el HTML principal e inyectar patch.js
  const stats = { intercepted: 0, skipped: 0 };

  await context.route(
    (url) => isTargetHost(url.hostname),
    async (route) => {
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
  );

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
  const page = context.pages()[0] || (await context.newPage());
  context.pages().forEach(wire);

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

  if (!o['no-watch'] && !o['no-patch']) {
    let t;
    fs.watch(path.dirname(patchFile), (ev, fname) => {
      if (fname !== path.basename(patchFile)) return;
      clearTimeout(t);
      t = setTimeout(async () => {
        console.log(c.cyan('↻ patch.js cambio, recargando…'));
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