'use strict';
// Minifica los scripts JS de assets/ -> *.min.js (los que carga la app):
//   patch.js                   -> patch.min.js
//   native-keyboard-bridge.js  -> native-keyboard-bridge.min.js
// Uso: cd web-sandbox && npm install && npm run minify
const fs = require('fs');
const path = require('path');
const { transformSync } = require('esbuild');

const dir = path.join(__dirname, '..', 'android-app', 'app', 'src', 'main', 'assets');
const FILES = ['patch', 'native-keyboard-bridge'];

for (const name of FILES) {
  const srcPath = path.join(dir, name + '.js');
  if (!fs.existsSync(srcPath)) {
    console.error('minify: no existe ' + srcPath);
    process.exit(1);
  }
  const src = fs.readFileSync(srcPath, 'utf8');
  const { code } = transformSync(src, { minify: true, target: 'chrome80', legalComments: 'none', charset: 'utf8' });
  fs.writeFileSync(path.join(dir, name + '.min.js'), code);
  console.log(`${name}.min.js: ${src.length} -> ${code.length} bytes`);
}
