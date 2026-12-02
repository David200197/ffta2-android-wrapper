// patch-server/server.js
// Sirve /patch.js (el parche que la app Android inyecta en ffta2.dev) y una
// pagina de estado en /. Escucha en 0.0.0.0:8787 para que el movil lo alcance
// por la IP de tu PC en la red Wi-Fi.
//
// Uso:  node server.js
// Luego edita patch.js en este mismo directorio y refresca la app del movil.

const http = require('http');
const fs = require('fs');
const path = require('path');
const os = require('os');

const PORT = process.env.PORT || 8787;
const PATCH_FILE = path.join(__dirname, 'patch.js');

function readPatch() {
  return fs.readFileSync(PATCH_FILE, 'utf8');
}

function lanIp() {
  const ifaces = os.networkInterfaces();
  for (const name of Object.keys(ifaces)) {
    for (const iface of ifaces[name] || []) {
      if (iface.family === 'IPv4' && !iface.internal) return iface.address;
    }
  }
  return '127.0.0.1';
}

function esc(s) {
  return s.replace(/[&<>]/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;' }[c]));
}

const server = http.createServer((req, res) => {
  const u = (req.url || '').split('?')[0];
  res.setHeader('Access-Control-Allow-Origin', '*');

  if (u === '/patch.js') {
    let body;
    try { body = readPatch(); }
    catch (e) {
      res.writeHead(500, { 'Content-Type': 'text/plain' });
      res.end('// patch.js no encontrado: ' + e.message);
      return;
    }
    res.writeHead(200, {
      'Content-Type': 'application/javascript; charset=utf-8',
      'Cache-Control': 'no-cache, no-store, must-revalidate',
    });
    res.end(body);
    return;
  }

  // Pagina de estado
  const ip = lanIp();
  const patch = readPatch();
  const html = `<!doctype html><meta charset=utf-8>
<title>ffta2 patch-server</title>
<body style="font-family:system-ui,Arial;padding:2rem;line-height:1.5;background:#0f1216;color:#ddd">
<h1 style="color:#3fa9ff">ffta2 patch-server</h1>
<p>Sirviendo <code>/patch.js</code> desde <code>${esc(PATCH_FILE)}</code>.</p>
<p>Edita ese archivo en tu PC y refresca la app del movil (cierra y abre ffta2, o pull-to-refresh) para ver los cambios.</p>
<h2>URL que va en <code>MainActivity.kt</code> &rarr; <code>PATCH_URL</code>:</h2>
<pre style="background:#1d2230;padding:1rem;border-radius:6px;color:#7fdb7f">http://${ip}:${PORT}/patch.js</pre>
<h2>Contenido actual de <code>patch.js</code> (${Buffer.byteLength(patch)} bytes):</h2>
<pre style="background:#1d2230;padding:1rem;border-radius:6px;white-space:pre-wrap;overflow:auto;max-height:60vh">${esc(patch)}</pre>`;
  res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
  res.end(html);
});

server.listen(PORT, '0.0.0.0', () => {
  const ip = lanIp();
  console.log('\n  patch-server listo.');
  console.log('  Patch URL:  http://' + ip + ':' + PORT + '/patch.js');
  console.log('  (local:     http://localhost:' + PORT + '/patch.js)');
  console.log('\n  Pon esa URL en android-app/app/src/main/java/com/ffta2/wrapper/MainActivity.kt');
  console.log('  -> const val PATCH_URL = "http://' + ip + ':' + PORT + '/patch.js"\n');
});
