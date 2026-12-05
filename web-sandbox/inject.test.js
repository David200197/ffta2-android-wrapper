'use strict';
// Prueba rapida de la logica de inyeccion (sin red ni navegador).
const assert = require('assert');
const { injectPatch } = require('../sandbox.js');

const patch = "console.log('$& ${x} $1');";

// 1) Inyecta justo despues de <head>, sin interpretar $ como grupos de regex
let r = injectPatch('<html><head><meta charset="utf-8"></head><body></body></html>', patch);
assert.strictEqual(r.mode, 'head');
assert.ok(r.html.startsWith('<html><head><script>\n' + patch + '\n</script><meta'));

// 2) <head ...> con atributos
r = injectPatch('<html><HEAD lang="es"><title>x</title></HEAD></html>', patch);
assert.ok(r.html.includes('<HEAD lang="es"><script>'));

// 3) <header> NO debe confundirse con <head>
r = injectPatch('<body><header>hola</header></body>', patch);
assert.strictEqual(r.mode, 'prepend');
assert.ok(r.html.startsWith('<script>'));

// 4) Solo se inyecta una vez
r = injectPatch('<head></head><head></head>', patch);
assert.strictEqual(r.html.split('<script>').length - 1, 1);

console.log('inject.test.js OK');
