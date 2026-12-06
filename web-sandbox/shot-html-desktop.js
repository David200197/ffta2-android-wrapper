#!/usr/bin/env node
'use strict';

/**
 * web-sandbox/shot-html.js
 *
 * Version desktop de ".\dev shot-html". Reusa EXACTAMENTE la misma
 * estrategia de inyeccion que sandbox.js (interceptar SOLO el doc HTML
 * principal de ffta2.dev, inyectar <script>patch.js</script> tras <head>,
 * CSP stripping, red de seguridad en 'load' si el patch no corrio).
 *
 * Diferencia: en vez de quedarse interactivo, vuelca el DOM vivo + CSS + JS
 * a ../screenshot/html-desktop-<stamp>/ con index.html, css/, js/, meta.json
 * y context.md (listo para pegarle a un LLM).
 *
 * Uso:
 *   node shot-html.js
 *   node shot-html.js --headed
 *   node shot-html.js --width 1440 --height 900 --wait 5000
 *   node shot-html.js --url https://ffta2.dev/some/route
 *   node shot-html.js --headed --profile .profile-shot   (login persistente)
 *   node shot-html.js --no-patch                         (sitio crudo, comparar)
 */

const fs = require('fs');
const path = require('path');
const { parseArgs } = require('util');

const ROOT        = __dirname;
const PATCH_PATH  = path.resolve(ROOT, '..', 'android-app', 'app', 'src', 'main', 'assets', 'patch.js');
const OUT_BASE    = path.resolve(ROOT, '..', 'screenshot');
const DEFAULT_URL = 'https://ffta2.dev/';

const DESKTOP_UA =
  'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 ' +
  '(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36';

const MINIMAL_FALLBACK =
  "(function(){window.__ffta2Patch={v:'fallback',at:Date.now()};" +
  'var r=window.matchMedia.bind(window);' +
  'window.matchMedia=function(q){var m=r(q);' +
  'if(/\\(\\s*pointer\\s*:\\s*coarse\\s*\\)/.test(q))' +
  "try{Object.defineProperty(m,'matches',{get:function(){return /(\\(\\s*pointer\\s*:\\s*fine\\s*\\))/.test(q)},configurable:true})}catch(e){}" +
  "return m};console.warn('[ffta2-wrapper] patch.js no encontrado; fallback minimo')})();";

// ---------------------------------------------------------------- utilidades

const c = {
  dim:    s => `\x1b[2m${s}\x1b[0m`,
  red:    s => `\x1b[31m${s}\x1b[0m`,
  green:  s => `\x1b[32m${s}\x1b[0m`,
  yellow: s => `\x1b[33m${s}\x1b[0m`,
  cyan:   s => `\x1b[36m${s}\x1b[0m`,
};

const stamp = () => {
  const d = new Date(), p = n => String(n).padStart(2, '0');
  return `${d.getFullYear()}${p(d.getMonth()+1)}${p(d.getDate())}-${p(d.getHours())}${p(d.getMinutes())}${p(d.getSeconds())}`;
};
const sanitize = n => n.replace(/[^\w.\-]/g, '_');
function filenameFromUrl(href) {
  try {
    const u = new URL(href);
    const seg = u.pathname.split('/').filter(Boolean).pop() || '';
    return decodeURIComponent(seg);
  } catch { return ''; }
}

/** Inyecta el patch tras <head> (o al principio si no hay). Igual que sandbox.js. */
function injectPatch(html, patch) {
  const inject = `<script>\n${patch}\n</script>`;
  const headRe = /<head(?=[\s>])[^>]*>/i;
  if (headRe.test(html)) {
    return { html: html.replace(headRe, m => m + inject), mode: 'head' };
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

// ----------------------------------------- JS de extraccion (corre en la pagina)
// Mismo codigo que Cmd-ShotHtml del dev.ps1. fetch() es same-origin contra
// ffta2.dev, asi que sirve tanto para CSS/JS externos como inline.

const CSS_JS = `(async function() {
  var sheets = Array.from(document.styleSheets);
  var result = [];
  for (var i = 0; i < sheets.length; i++) {
    var s = sheets[i];
    if (s.href) {
      try {
        var r = await fetch(s.href, { credentials: "include" });
        var text = await r.text();
        result.push({ index: i, href: s.href, content: text, ok: true });
      } catch(e) {
        var fallback = "";
        try {
          var parts = [];
          for (var j = 0; j < s.cssRules.length; j++) parts.push(s.cssRules[j].cssText);
          fallback = parts.join("\\n\\n");
        } catch(e2) {}
        result.push({ index: i, href: s.href, content: fallback || ("/* FETCH FAILED: " + e.message + " */"), ok: false });
      }
    } else {
      var inline = "";
      try {
        var parts = [];
        for (var j = 0; j < s.cssRules.length; j++) parts.push(s.cssRules[j].cssText);
        inline = parts.join("\\n\\n");
      } catch(e) {
        inline = s.ownerNode ? s.ownerNode.textContent : "";
      }
      result.push({ index: i, href: "", content: inline, ok: true });
    }
  }
  return JSON.stringify(result);
})()`;

const JS_JS = `(async function() {
  var scripts = Array.from(document.scripts);
  var result = [];
  for (var i = 0; i < scripts.length; i++) {
    var s = scripts[i];
    if (s.src) {
      try {
        var r = await fetch(s.src, { credentials: "include" });
        var text = await r.text();
        result.push({ index: i, src: s.src, content: text, ok: true });
      } catch(e) {
        result.push({ index: i, src: s.src, content: "/* FETCH FAILED: " + e.message + " */", ok: false });
      }
    } else {
      result.push({ index: i, src: "", content: s.textContent || "", ok: true });
    }
  }
  return JSON.stringify(result);
})()`;

// ---------------------------------------------------------------------- help

const HELP = `
shot-html-desktop — captura DOM+CSS+JS de ffta2.dev en Chromium desktop

Uso:  node shot-html.js [opciones]     (o: npm run shot-html -- [opciones])

Pagina / parche
  --url <url>        Pagina a abrir               (def: ${DEFAULT_URL})
  --patch <archivo>  patch.js a inyectar          (def: ../android-app/.../assets/patch.js)
  --no-patch         No inyectar nada (captura el sitio crudo)

Viewport
  --width <px>       Ancho                        (def: 1280)
  --height <px>      Alto                         (def: 800)
  (desktop real: pointer:fine, isMobile:false, sin touch, @1x)

Ejecucion
  --wait <ms>        Espera tras "load" antes de extraer   (def: 4000)
  --headed           Muestra el navegador
  --profile <dir>    Perfil persistente (conserva cookies de Discord)
                     Sin esto: contexto efimero, sin sesion
  --quiet            Solo warnings/errores y logs del parche
  -h, --help         Esta ayuda

Navegador
  Por defecto usa el Chrome del sistema (channel 'chrome').
  Override con PW_CHANNEL: chrome | msedge | chromium | (vacio)

Salida
  ../screenshot/html-desktop-YYYYMMDD-HHMMSS/
    index.html   DOM vivo post-JS
    css/*.css    cada <link> y cada <style> inline
    js/*.js      cada <script src> y cada <script> inline
    meta.json    URL, titulo, viewport, UA, stats de intercepcion
    context.md   TODO pegado en un solo markdown para LLM
`;

// ---------------------------------------------------------------------- main

async function main() {
  const { chromium } = require('playwright');

  let o;
  try {
    ({ values: o } = parseArgs({
      options: {
        url:        { type: 'string',  default: DEFAULT_URL },
        patch:      { type: 'string',  default: PATCH_PATH },
        'no-patch': { type: 'boolean', default: false },
        width:      { type: 'string',  default: '1280' },
        height:     { type: 'string',  default: '800' },
        wait:       { type: 'string',  default: '4000' },
        headed:     { type: 'boolean', default: false },
        profile:    { type: 'string' },
        quiet:      { type: 'boolean', default: false },
        help:       { type: 'boolean', short: 'h', default: false },
      },
    }));
  } catch (e) {
    console.error(c.red(e.message));
    console.log(HELP);
    process.exit(1);
  }
  if (o.help) return console.log(HELP);

  const width    = Number(o.width);
  const height   = Number(o.height);
  const waitMs   = Number(o.wait);
  const patchFile = path.resolve(o.patch);
  const headless = !o.headed;

  const extraHost = (() => { try { return new URL(o.url).hostname; } catch { return null; } })();
  const isTargetHost = h =>
    !!h && (h === 'ffta2.dev' || h.endsWith('.ffta2.dev') || h === extraHost);

  fs.mkdirSync(OUT_BASE, { recursive: true });

  const channel = (process.env.PW_CHANNEL ?? 'chrome').trim();
  const launchOpts = { headless };
  if (channel) launchOpts.channel = channel;

  console.log(c.cyan('shot-html-desktop'));
  console.log(`  url      ${o.url}`);
  console.log(`  patch    ${o['no-patch'] ? c.yellow('(desactivado)') : patchFile}`);
  console.log(`  viewport ${width}x${height} @1x (desktop, pointer:fine)`);
  console.log(`  chrome   ${channel || '(Chromium empaquetado)'}`);
  console.log(`  modo     ${headless ? 'headless' : 'headed'}${o.profile ? ` · perfil ${o.profile}` : ' · efimero'}\n`);

  // Desktop real: sin isMobile/hasTouch. El patch.js sobreescribe matchMedia
  // igual (aunque ya es (pointer: fine) natural), y sirve para verificar que
  // el resto del parche (viewport, layout, __ffta2Patch) tambien corre.
  const ctxOpts = {
    userAgent: DESKTOP_UA,
    viewport: { width, height },
    screen:   { width, height },
    deviceScaleFactor: 1,
    isMobile: false,
    hasTouch: false,
    serviceWorkers: 'block',
  };

  let browser = null;
  let context;
  if (o.profile) {
    context = await chromium.launchPersistentContext(path.resolve(o.profile), { ...ctxOpts, ...launchOpts });
  } else {
    browser = await chromium.launch(launchOpts);
    context = await browser.newContext(ctxOpts);
  }

  // ---- CAPA 1: interceptar HTML principal e inyectar patch.js
  const stats = { intercepted: 0, skipped: 0 };
  await context.route(
    url => isTargetHost(url.hostname),
    async route => {
      const req = route.request();
      const isMainDoc =
        req.isNavigationRequest() && req.frame().parentFrame() === null && req.resourceType() === 'document';
      if (!isMainDoc) return route.continue();
      if (req.method().toUpperCase() !== 'GET') return route.continue();
      if (o['no-patch']) return route.continue();

      try {
        const resp = await route.fetch({ maxRedirects: 0 });
        const ct   = resp.headers()['content-type'] || '';
        if (!resp.ok() || !/text\/html/i.test(ct)) {
          stats.skipped++;
          return route.fulfill({ response: resp });
        }
        const original = await resp.text();
        const patch    = readPatch(patchFile);
        const { html, mode } = injectPatch(original, patch);

        const headers = { ...resp.headers() };
        for (const h of ['content-length', 'content-encoding', 'transfer-encoding',
          'content-security-policy', 'content-security-policy-report-only']) delete headers[h];
        headers['content-type'] = 'text/html; charset=utf-8';

        stats.intercepted++;
        console.log(c.green(`◀ HTML parcheado (${mode}): ${req.url()} [${original.length} -> ${html.length} chars, patch ${patch.length}]`));
        return route.fulfill({ status: resp.status(), headers, body: html });
      } catch (e) {
        console.log(c.red(`✖ intercept FALLO, cae al original: ${e.message}`));
        return route.continue().catch(() => {});
      }
    }
  );

  // ---- logs de la pagina + CAPA 2 (red de seguridad en 'load')
  const page  = context.pages()[0] || (await context.newPage());
  const clean = s => s.replace(/%c/g, '').replace(/color:#3fa9ff;font-weight:bold\s?/g, '');

  page.on('console', m => {
    const text    = clean(m.text());
    const isPatch = text.includes('[ffta2-wrapper]');
    if (o.quiet && !isPatch && !['warning', 'error'].includes(m.type())) return;
    const line = `[${m.type()}] ${text}`;
    if (m.type() === 'error')        console.log(c.red(line));
    else if (m.type() === 'warning') console.log(c.yellow(line));
    else if (isPatch)                console.log(c.dim(line));
  });
  page.on('pageerror', e => console.log(c.red(`[pageerror] ${e.message}`)));

  page.on('load', async () => {
    if (o['no-patch']) return;
    let host = '';
    try { host = new URL(page.url()).hostname; } catch { return; }
    if (!isTargetHost(host)) return;
    const present = await page.evaluate(() => !!window.__ffta2Patch).catch(() => true);
    if (present) return;
    const js = `(() => { (function(){\n${readPatch(patchFile)}\n})(); return 'late-injected'; })()`;
    const r  = await page.evaluate(js).catch(e => `error: ${e.message}`);
    console.log(c.yellow(`⚠ patch no estaba presente tras la carga (${r}); re-inyectado tarde`));
  });

  // ---- navegar
  console.log(c.dim(`Navegando a ${o.url} ...`));
  try {
    await page.goto(o.url, { waitUntil: 'load', timeout: 45000 });
  } catch (e) {
    console.log(c.red(`✖ goto: ${e.message}`));
  }
  if (waitMs > 0) {
    console.log(c.dim(`Esperando ${waitMs}ms extra ...`));
    await page.waitForTimeout(waitMs);
  }

  // ---- extraer
  console.log(c.dim('Capturando HTML ...'));
  const outerHtml = await page.evaluate(() => document.documentElement.outerHTML);
  const title     = await page.title();
  const finalUrl  = page.url();
  const innerSize = await page.evaluate(() => [innerWidth, innerHeight]);

  const dir    = path.join(OUT_BASE, `html-desktop-${stamp()}`);
  const cssDir = path.join(dir, 'css');
  const jsDir  = path.join(dir, 'js');
  fs.mkdirSync(cssDir, { recursive: true });
  fs.mkdirSync(jsDir,  { recursive: true });
  fs.writeFileSync(path.join(dir, 'index.html'), outerHtml, 'utf8');
  console.log(c.green(`  HTML: ${outerHtml.length} chars -> index.html`));

  console.log(c.dim('Capturando CSS ...'));
  const cssData = JSON.parse(await page.evaluate(CSS_JS) || '[]');
  const cssFiles = [];
  const usedCss  = {};
  for (const s of cssData) {
    let name = s.href ? (filenameFromUrl(s.href) || `stylesheet-${s.index}.css`)
                      : `inline-${s.index}.css`;
    name = sanitize(name);
    if (usedCss[name] !== undefined) {
      usedCss[name]++;
      name = `${name.replace(/\.[^.]+$/, '')}-${usedCss[name]}.css`;
    } else usedCss[name] = 0;
    fs.writeFileSync(path.join(cssDir, name), s.content, 'utf8');
    cssFiles.push({ name, content: s.content, source: s.href || '' });
  }
  console.log(c.green(`  CSS: ${cssFiles.length} archivos -> css/`));

  console.log(c.dim('Capturando JS ...'));
  const jsData  = JSON.parse(await page.evaluate(JS_JS) || '[]');
  const jsFiles = [];
  const usedJs  = {};
  for (const s of jsData) {
    let name = s.src ? (filenameFromUrl(s.src) || `script-${s.index}.js`)
                     : `inline-${s.index}.js`;
    name = sanitize(name);
    if (usedJs[name] !== undefined) {
      usedJs[name]++;
      name = `${name.replace(/\.[^.]+$/, '')}-${usedJs[name]}.js`;
    } else usedJs[name] = 0;
    fs.writeFileSync(path.join(jsDir, name), s.content, 'utf8');
    jsFiles.push({ name, content: s.content, source: s.src || '' });
  }
  console.log(c.green(`  JS: ${jsFiles.length} archivos -> js/`));

  // ---- meta.json
  const meta = {
    source: 'desktop-playwright',
    url: finalUrl,
    title,
    timestamp: new Date().toISOString().replace('T', ' ').slice(0, 19),
    viewport: { width, height },
    innerSize,
    userAgent: await page.evaluate(() => navigator.userAgent),
    intercepted: stats.intercepted,
    skipped: stats.skipped,
    htmlFile: 'index.html',
    cssCount: cssFiles.length,
    jsCount: jsFiles.length,
  };
  fs.writeFileSync(path.join(dir, 'meta.json'), JSON.stringify(meta, null, 2), 'utf8');

  // ---- context.md
  console.log(c.dim('Generando context.md ...'));
  const L = [];
  L.push('# Contexto capturado - ffta2-android-wrapper (desktop)');
  L.push('');
  L.push(`- **Source:** desktop-playwright`);
  L.push(`- **URL:** ${finalUrl}`);
  L.push(`- **Titulo:** ${title}`);
  L.push(`- **Timestamp:** ${meta.timestamp}`);
  L.push(`- **Viewport:** ${width}x${height} (inner ${innerSize[0]}x${innerSize[1]})`);
  L.push(`- **HTML:** ${outerHtml.length} chars`);
  L.push(`- **CSS:** ${cssFiles.length} archivos`);
  L.push(`- **JS:** ${jsFiles.length} archivos`);
  L.push('');
  L.push('---');
  L.push('');
  L.push('## HTML (index.html)');
  L.push('');
  L.push('```html');
  L.push(outerHtml);
  L.push('```');
  L.push('');
  L.push('---');
  L.push('');
  L.push('## CSS');
  L.push('');
  for (const f of cssFiles) {
    L.push(`### css/${f.name}  —  ${f.source || '(inline)'}`);
    L.push(''); L.push('```css'); L.push(f.content); L.push('```'); L.push('');
  }
  L.push('---');
  L.push('');
  L.push('## JS');
  L.push('');
  for (const f of jsFiles) {
    L.push(`### js/${f.name}  —  ${f.source || '(inline)'}`);
    L.push(''); L.push('```js'); L.push(f.content); L.push('```'); L.push('');
  }
  const ctx = L.join('\n');
  fs.writeFileSync(path.join(dir, 'context.md'), ctx, 'utf8');
  console.log(c.green(`  context.md (${ctx.length} chars)`));

  try { await context.close(); } catch {}
  try { if (browser) await browser.close(); } catch {}

  console.log('');
  console.log(c.cyan(`📁 ${dir}`));
  console.log(`   index.html  (DOM vivo, ${outerHtml.length} chars)`);
  console.log(`   css/        (${cssFiles.length} archivos)`);
  console.log(`   js/         (${jsFiles.length} archivos)`);
  console.log(`   meta.json   (source, viewport, UA, stats)`);
  console.log(`   context.md  (TODO pegado en un solo markdown para LLM)`);
}

module.exports = { injectPatch, DESKTOP_UA };

if (require.main === module) {
  main().catch(e => {
    console.error(c.red(e.stack || e.message));
    process.exit(1);
  });
}