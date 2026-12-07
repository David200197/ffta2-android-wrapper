'use strict';
// Minifica assets/patch.js -> assets/patch.min.js (el que carga la app).
// Uso: cd web-sandbox && npm install && npm run minify
const fs = require('fs');
const path = require('path');
const { transformSync } = require('esbuild');

const dir = path.join(__dirname, '..', 'android-app', 'app', 'src', 'main', 'assets');
const src = fs.readFileSync(path.join(dir, 'patch.js'), 'utf8');
const { code } = transformSync(src, { minify: true, target: 'chrome80', legalComments: 'none', charset: 'utf8' });
fs.writeFileSync(path.join(dir, 'patch.min.js'), code);
console.log(`patch.min.js: ${src.length} -> ${code.length} bytes`);
