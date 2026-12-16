#!/usr/bin/env node
'use strict';
/**
 * Test del puente JS del teclado nativo (assets/native-keyboard-bridge.js).
 *
 * Carga el archivo JS (por defecto el fuente; pasa la ruta del .min.js como
 * argumento para probar tambien el minificado) y lo ejecuta en un DOM simulado,
 * cubriendo: apertura por focusin, supresion de autofocus, cambio de campo,
 * blur con cierre, __nkSet (setter nativo + evento input, el truco de
 * React), __nkEnter (Enter COMPLETO: keydown -> change -> submit del form
 * -> keyup), __nkCommit (change solo si hubo edicion, SIN blur), guarda
 * anti-rebote (__nkClosedAt), re-apertura por click, campos no editables
 * y campos ocultos.
 */

const fs = require('fs');
const vm = require('vm');
const path = require('path');

const JS_FILE = path.resolve(
  process.argv[2] ||
  path.join(__dirname, '..', 'android-app', 'app', 'src', 'main', 'assets', 'native-keyboard-bridge.js')
);

// ---------------------------------------------------------------------------
// Cargar el puente desde su archivo JS (fuente o minificado)
// ---------------------------------------------------------------------------
if (!fs.existsSync(JS_FILE)) {
  console.error('FAIL: no se encontro ' + JS_FILE);
  process.exit(1);
}
const BRIDGE_JS = fs.readFileSync(JS_FILE, 'utf8').replace(/\r\n/g, '\n');
console.log('Puente: ' + path.basename(JS_FILE) + ' (' + BRIDGE_JS.length + ' bytes)');

// ---------------------------------------------------------------------------
// DOM simulado
// ---------------------------------------------------------------------------
function makeEl(tag, attrs = {}) {
  attrs = Object.assign({}, attrs);
  const el = {
    tagName: String(tag).toUpperCase(),
    _value: attrs.value || '',
    maxLength: attrs.maxLength !== undefined ? attrs.maxLength : -1,
    readOnly: !!attrs.readOnly,
    disabled: !!attrs.disabled,
    isContentEditable: !!attrs.isContentEditable,
    textContent: attrs.textContent || '',
    shadowRoot: null,
    dispatched: [],
    blurCount: 0,
    nodeType: 1,
    getAttribute(name) {
      return attrs[name] !== undefined ? String(attrs[name]) : null;
    },
    setAttribute(name, v) {
      attrs[name] = String(v);
    },
    querySelectorAll() {
      return [];
    },
    getBoundingClientRect() {
      return { width: attrs.w !== undefined ? attrs.w : 120, height: attrs.h !== undefined ? attrs.h : 32 };
    },
    closest() {
      return attrs.form !== undefined ? attrs.form : null;
    },
    dispatchEvent(ev) {
      el.dispatched.push(ev);
      return true;
    },
    blur() {
      el.blurCount++;
    },
    focus() {
      /* el test mueve activeElement a mano */
    },
  };
  Object.defineProperty(el, 'value', {
    get() {
      return el._value;
    },
    set(v) {
      el._value = String(v);
      el.valueSetPlain = true; // marca: se uso el setter directo de instancia
    },
    configurable: true,
  });
  return el;
}

function makeSandbox() {
  const listeners = {};
  const calls = { onFocus: [], onBlur: 0, onReady: [] };

  const document = {
    body: makeEl('body'),
    documentElement: makeEl('html'),
    activeElement: null,
    addEventListener(type, fn) {
      (listeners[type] = listeners[type] || []).push(fn);
    },
  };
  document.body.tagName = 'BODY';
  document.documentElement.tagName = 'HTML';

  class FakeEvent {
    constructor(type, opts = {}) {
      this.type = type;
      this.bubbles = !!opts.bubbles;
      this._target = opts.target || null;
    }
  }

  class FakeKeyboardEvent extends FakeEvent {
    constructor(type, opts = {}) {
      super(type, opts);
      this.key = opts.key;
      this.code = opts.code;
    }
  }

  const sandbox = {
    document,
    location: { host: 'ffta2.dev' },
    Event: FakeEvent,
    KeyboardEvent: FakeKeyboardEvent,
    setTimeout,
    clearTimeout,
    Date,
    JSON,
    Object,
    console,
    HTMLElement: { prototype: { focus() {} } },
    MutationObserver: class { observe() {} },
    HTMLInputElement: { prototype: {} },
    HTMLTextAreaElement: { prototype: {} },
  };
  // Truco "nativo" de React: value como accesor en el PROTOTIPO
  let protoSetCount = 0;
  Object.defineProperty(sandbox.HTMLInputElement.prototype, 'value', {
    get() {
      return this._v === undefined ? '' : this._v;
    },
    set(v) {
      protoSetCount++;
      this._v = String(v);
    },
    configurable: true,
  });
  Object.defineProperty(sandbox.HTMLTextAreaElement.prototype, 'value', {
    get() {
      return this._v === undefined ? '' : this._v;
    },
    set(v) {
      protoSetCount++;
      this._v = String(v);
    },
    configurable: true,
  });
  sandbox.window = sandbox;
  sandbox.NativeKeyboardBridge = {
    onFocus(json) {
      calls.onFocus.push(JSON.parse(json));
    },
    onBlur() {
      calls.onBlur++;
    },
    onReady(host) {
      calls.onReady.push(host);
    },
  };

  const ctx = vm.createContext(sandbox);
  const api = {
    calls,
    protoSetCount: () => protoSetCount,
    dispatch(type, target) {
      const ev = {
        type,
        target,
        composedPath: () => [target],
      };
      (listeners[type] || []).forEach((fn) => fn(ev));
    },
    touch() {
      api.dispatch('touchstart', document.body);
    },
  };
  return { ctx, sandbox, api };
}

// ---------------------------------------------------------------------------
// Utilidades de asercion
// ---------------------------------------------------------------------------
let failures = 0;
function check(name, cond, extra) {
  if (cond) {
    console.log('  OK  ' + name);
  } else {
    failures++;
    console.log('  FAIL ' + name + (extra !== undefined ? ' -> ' + JSON.stringify(extra) : ''));
  }
}
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

// ---------------------------------------------------------------------------
// Tests
// ---------------------------------------------------------------------------
async function run() {
  console.log('== 1. Instalacion del puente ==');
  {
    const { ctx, sandbox, api } = makeSandbox();
    vm.runInContext(BRIDGE_JS, ctx);
    check('onReady con el host del juego', api.calls.onReady.length === 1 && api.calls.onReady[0] === 'ffta2.dev', api.calls.onReady);
    check('flag window.__nkBridge puesto', sandbox.window.__nkBridge === true);
    check('sin focusin no hay onFocus', api.calls.onFocus.length === 0);
    check('__nkSet/__nkEnter/__nkCommit definidos', typeof sandbox.window.__nkSet === 'function' && typeof sandbox.window.__nkEnter === 'function' && typeof sandbox.window.__nkCommit === 'function');
  }

  console.log('== 2. Autofocus al cargar la pagina: SUPRIMIDO ==');
  {
    const { ctx, sandbox, api } = makeSandbox();
    vm.runInContext(BRIDGE_JS, ctx);
    const input = makeEl('input', { type: 'text', value: '', placeholder: 'Chat...' });
    sandbox.document.activeElement = input;
    api.dispatch('focusin', input); // sin touchstart previo
    check('autofocus sin toque NO abre', api.calls.onFocus.length === 0);
  }

  console.log('== 3. Toque del usuario sobre el campo: ABRE ==');
  {
    const { ctx, sandbox, api } = makeSandbox();
    vm.runInContext(BRIDGE_JS, ctx);
    const input = makeEl('input', { type: 'text', value: 'hola', placeholder: 'Di algo...', maxLength: 120 });
    sandbox.document.activeElement = input;
    api.touch();
    api.dispatch('focusin', input);
    check('focusin con toque abre el teclado', api.calls.onFocus.length === 1, api.calls.onFocus);
    if (api.calls.onFocus.length === 1) {
      const info = api.calls.onFocus[0];
      check('value llega al nativo', info.value === 'hola', info);
      check('placeholder llega', info.placeholder === 'Di algo...', info);
      check('maxLength llega', info.maxLength === 120, info);
      check('multiline=false', info.multiline === false, info);
      check('visible=true', info.visible === true, info);
      check('password=false', info.password === false, info);
      check('host llega', info.host === 'ffta2.dev', info);
      check('label = placeholder (titulo del campo)', info.label === 'Di algo...', info);
      check('type llega (number/tel -> capa simbolos)', info.type === 'text', info);
    }
  }

  console.log('== 4. __nkSet: truco React (setter del prototipo + input) ==');
  {
    const { ctx, sandbox, api } = makeSandbox();
    vm.runInContext(BRIDGE_JS, ctx);
    const input = makeEl('input', { type: 'text', value: '' });
    sandbox.document.activeElement = input;
    sandbox.window.__nkSet('Hero magico');
    check('valor escrito en el campo', input._v === 'Hero magico', input._v);
    check('se uso el SETTER DEL PROTOTIPO (React lo ve)', api.protoSetCount() === 1 && !input.valueSetPlain, { proto: api.protoSetCount(), plain: !!input.valueSetPlain });
    check('evento input despachado (burbujea)', input.dispatched.length === 1 && input.dispatched[0].type === 'input' && input.dispatched[0].bubbles === true, input.dispatched.map((e) => e.type));
  }

  console.log('== 5. __nkEnter: Enter completo (keydown -> keyup) ==');
  {
    const { ctx, sandbox, api } = makeSandbox();
    vm.runInContext(BRIDGE_JS, ctx);
    const input = makeEl('input', { type: 'text' });
    sandbox.document.activeElement = input;
    sandbox.window.__nkEnter();
    const types = input.dispatched.map((e) => e.type);
    check('keydown + keyup despachados', types.join(',') === 'keydown,keyup', types);
    const ev = input.dispatched[0];
    check('key=Enter', ev.key === 'Enter');
    check('keyCode=13 (via getter)', ev.keyCode === 13);
    check('which=13 (via getter)', ev.which === 13);
  }

  console.log('== 5b. __nkEnter(true): keydown -> change -> submit -> keyup ==');
  {
    const { ctx, sandbox, api } = makeSandbox();
    vm.runInContext(BRIDGE_JS, ctx);
    let submits = 0;
    const form = { requestSubmit() { submits++; } };
    const input = makeEl('input', { type: 'text', form });
    sandbox.document.activeElement = input;
    sandbox.window.__nkEnter(true); // dirty: hubo edicion
    const types = input.dispatched.map((e) => e.type);
    check('keydown -> change -> keyup (en orden)', types.join(',') === 'keydown,change,keyup', types);
    check('change burbujear', input.dispatched[1].bubbles === true);
    check('form.requestSubmit llamado', submits === 1, submits);
    // sin edicion NO se dispara change (el nativo pasa dirty=false)
    const input2 = makeEl('input', { type: 'text' });
    sandbox.document.activeElement = input2;
    sandbox.window.__nkEnter(false);
    check('sin dirty no hay change', input2.dispatched.map((e) => e.type).join(',') === 'keydown,keyup');
  }

  console.log('== 6. __nkCommit: change solo si hubo edicion (SIN blur) ==');
  {
    const { ctx, sandbox, api } = makeSandbox();
    vm.runInContext(BRIDGE_JS, ctx);
    const input = makeEl('input', { type: 'text' });
    sandbox.document.activeElement = input;
    sandbox.window.__nkCommit(true);
    const types = input.dispatched.map((e) => e.type);
    check('evento change despachado', types.join(',') === 'change', types);
    check('blur() NO llamado (el campo conserva el foco)', input.blurCount === 0);
    const input2 = makeEl('input', { type: 'text' });
    sandbox.document.activeElement = input2;
    sandbox.window.__nkCommit(false);
    check('sin edicion no se dispara change', input2.dispatched.length === 0, input2.dispatched.map((e) => e.type));
  }

  console.log('== 7. Blur real: cierra el teclado (tras 130ms) ==');
  {
    const { ctx, sandbox, api } = makeSandbox();
    vm.runInContext(BRIDGE_JS, ctx);
    const input = makeEl('input', { type: 'text' });
    sandbox.document.activeElement = input;
    api.touch();
    api.dispatch('focusin', input);
    check('abierto', api.calls.onFocus.length === 1);
    // el usuario toca el juego (no un campo): el campo pierde el foco
    sandbox.document.activeElement = sandbox.document.body;
    api.dispatch('focusout', input);
    await sleep(220);
    check('onBlur llega tras el focusout', api.calls.onBlur === 1, api.calls.onBlur);
  }

  console.log('== 8. Cambio de campo A->B: NO cierra ==');
  {
    const { ctx, sandbox, api } = makeSandbox();
    vm.runInContext(BRIDGE_JS, ctx);
    const a = makeEl('input', { type: 'text' });
    const b = makeEl('input', { type: 'text' });
    sandbox.document.activeElement = a;
    api.touch();
    api.dispatch('focusin', a);
    // pasa al campo B sin tocar el juego (tap directo sobre B)
    sandbox.document.activeElement = b;
    api.dispatch('focusout', a);
    api.dispatch('focusin', b);
    await sleep(220);
    check('dos onFocus (A y B)', api.calls.onFocus.length === 2, api.calls.onFocus.length);
    check('NO hubo onBlur', api.calls.onBlur === 0, api.calls.onBlur);
  }

  console.log('== 9. Anti-rebote: la pagina re-enfoca tras cerrar ==');
  {
    const { ctx, sandbox, api } = makeSandbox();
    vm.runInContext(BRIDGE_JS, ctx);
    const input = makeEl('input', { type: 'text' });
    sandbox.document.activeElement = input;
    api.touch();
    api.dispatch('focusin', input);
    check('abierto', api.calls.onFocus.length === 1);
    // el usuario cierra el teclado (nativo pone __nkClosedAt) y la pagina
    // re-enfoca el campo programaticamente, sin toque
    await sleep(10); // garantiza closedAt > lastTouch
    sandbox.window.__nkClosedAt = Date.now();
    sandbox.window.__nkOpen = 0;
    api.dispatch('focusin', input); // re-focus programatico
    check('refocus programatico ignorado', api.calls.onFocus.length === 1, api.calls.onFocus.length);
    // el usuario TOCA el campo: debe abrirse de nuevo
    await sleep(10); // en la vida real pasa mas de 1ms entre cerrar y tocar
    api.touch();
    api.dispatch('focusin', input);
    check('toque real reabre', api.calls.onFocus.length === 2, api.calls.onFocus.length);
  }

  console.log('== 10. Click en campo ya enfocado (reapertura) ==');
  {
    const { ctx, sandbox, api } = makeSandbox();
    vm.runInContext(BRIDGE_JS, ctx);
    const input = makeEl('input', { type: 'text' });
    sandbox.document.activeElement = input;
    sandbox.window.__nkOpen = 0;
    api.touch();
    api.dispatch('click', input);
    check('click sobre campo enfocado abre', api.calls.onFocus.length === 1, api.calls.onFocus.length);
    sandbox.window.__nkOpen = 1;
    api.dispatch('click', input);
    check('click con teclado ya abierto NO reabre', api.calls.onFocus.length === 1, api.calls.onFocus.length);
  }

  console.log('== 11. Campos no escribibles: ignorados ==');
  {
    const { ctx, sandbox, api } = makeSandbox();
    vm.runInContext(BRIDGE_JS, ctx);
    const file = makeEl('input', { type: 'file' });
    const ro = makeEl('input', { type: 'text', readOnly: true });
    const dis = makeEl('input', { type: 'text', disabled: true });
    const button = makeEl('button');
    sandbox.document.activeElement = file;
    api.touch();
    api.dispatch('focusin', file);
    api.dispatch('focusin', ro);
    api.dispatch('focusin', dis);
    api.dispatch('focusin', button);
    check('ninguno abre el teclado', api.calls.onFocus.length === 0, api.calls.onFocus.length);
  }

  console.log('== 11b. Campos number/tel: ABREN y reportan su type ==');
  {
    const { ctx, sandbox, api } = makeSandbox();
    vm.runInContext(BRIDGE_JS, ctx);
    const num = makeEl('input', { type: 'number' });
    sandbox.document.activeElement = num;
    api.touch();
    api.dispatch('focusin', num);
    check('number abre el teclado (capa ?123 en el nativo)', api.calls.onFocus.length === 1, api.calls.onFocus.length);
    check('type=number en la info', api.calls.onFocus.length === 1 && api.calls.onFocus[0].type === 'number', api.calls.onFocus[0]);
    const tel = makeEl('input', { type: 'tel' });
    sandbox.document.activeElement = tel;
    api.dispatch('focusin', tel);
    check('tel abre el teclado', api.calls.onFocus.length === 2, api.calls.onFocus.length);
    check('sin placeholder el titulo es "Type here"', api.calls.onFocus[1].label === 'Type here', api.calls.onFocus[1]);
  }

  console.log('== 12. Campos ocultos: solo si el foco viene de un toque ==');
  {
    const { ctx, sandbox, api } = makeSandbox();
    vm.runInContext(BRIDGE_JS, ctx);
    const hidden = makeEl('input', { type: 'text', w: 0, h: 0 });
    sandbox.document.activeElement = hidden;
    api.dispatch('focusin', hidden); // programatico
    check('oculto programatico ignorado', api.calls.onFocus.length === 0);
    api.touch();
    api.dispatch('focusin', hidden); // el usuario toco algo que enfoca el oculto
    check('oculto con toque abre (capturadores del emulador)', api.calls.onFocus.length === 1, api.calls.onFocus.length);
    check('visible=false en la info', api.calls.onFocus.length === 1 && api.calls.onFocus[0].visible === false, api.calls.onFocus[0]);
  }

  console.log('== 13. Textarea y password ==');
  {
    const { ctx, sandbox, api } = makeSandbox();
    vm.runInContext(BRIDGE_JS, ctx);
    const ta = makeEl('textarea', { value: 'linea1' });
    sandbox.document.activeElement = ta;
    api.touch();
    api.dispatch('focusin', ta);
    check('textarea multiline=true', api.calls.onFocus.length === 1 && api.calls.onFocus[0].multiline === true);
    const pw = makeEl('input', { type: 'password' });
    sandbox.document.activeElement = pw;
    api.dispatch('focusin', pw);
    check('password detectado', api.calls.onFocus.length === 2 && api.calls.onFocus[1].password === true, api.calls.onFocus[1]);
  }

  console.log('== 14. __nkSet en textarea usa su prototipo ==');
  {
    const { ctx, sandbox, api } = makeSandbox();
    vm.runInContext(BRIDGE_JS, ctx);
    const ta = makeEl('textarea');
    sandbox.document.activeElement = ta;
    sandbox.window.__nkSet('abc');
    check('textarea escrita', ta._v === 'abc' && api.protoSetCount() === 1, { v: ta._v, proto: api.protoSetCount() });
  }

  console.log('== 15. Doble instalacion (idempotente) ==');
  {
    const { ctx, sandbox, api } = makeSandbox();
    vm.runInContext(BRIDGE_JS, ctx);
    vm.runInContext(BRIDGE_JS, ctx); // lateInject cuando ya esta
    const input = makeEl('input', { type: 'text' });
    sandbox.document.activeElement = input;
    api.touch();
    api.dispatch('focusin', input);
    check('un solo onFocus tras doble install', api.calls.onFocus.length === 1, api.calls.onFocus.length);
    check('un solo onReady', api.calls.onReady.length === 1, api.calls.onReady.length);
  }

  console.log('');
  console.log('== 16. Foco programatico DESPUES del primer toque: NO abre ==');
  {
    const { ctx, sandbox, api } = makeSandbox();
    vm.runInContext(BRIDGE_JS, ctx);
    api.touch(); // el usuario toco algo (p.ej. un boton del menu)
    await sleep(1150); // ya pasaron >1s
    const input = makeEl('input', { type: 'text', placeholder: 'Chat...' });
    sandbox.document.activeElement = input;
    api.dispatch('focusin', input); // el juego hace input.focus() solo
    check('focus() del juego sin toque reciente NO abre', api.calls.onFocus.length === 0, api.calls.onFocus.length);
    api.touch();
    api.dispatch('focusin', input);
    check('toque real justo antes SI abre', api.calls.onFocus.length === 1, api.calls.onFocus.length);
  }

  console.log('== 17. inputmode="none" antes de que Chromium pida el IME ==');
  {
    const { ctx, sandbox, api } = makeSandbox();
    vm.runInContext(BRIDGE_JS, ctx);
    const input = makeEl('input', { type: 'text' });
    sandbox.document.activeElement = input;
    api.dispatch('focusin', input); // incluso sin toque (autofocus)
    check('focusin pone inputmode=none', input.getAttribute('inputmode') === 'none', input.getAttribute('inputmode'));
    const btn = makeEl('button');
    api.dispatch('focusin', btn);
    check('un boton NO se toca', btn.getAttribute('inputmode') === null);
    const input2 = makeEl('input', { type: 'text' });
    sandbox.HTMLElement.prototype.focus.call(input2);
    check('input.focus() programatico tambien lo recibe', input2.getAttribute('inputmode') === 'none');
  }

  console.log('== 18. Click sin toque reciente: NO abre ==');
  {
    const { ctx, sandbox, api } = makeSandbox();
    vm.runInContext(BRIDGE_JS, ctx);
    const input = makeEl('input', { type: 'text' });
    sandbox.document.activeElement = input;
    sandbox.window.__nkOpen = 0;
    api.dispatch('click', input); // sin ningun toque previo
    check('click sin toque no abre', api.calls.onFocus.length === 0, api.calls.onFocus.length);
    api.touch();
    api.dispatch('click', input);
    check('click con toque reciente abre', api.calls.onFocus.length === 1, api.calls.onFocus.length);
  }

  console.log('== 19. __nkForce (fallback): abre solo si hay un campo enfocado de verdad ==');
  {
    const { ctx, sandbox, api } = makeSandbox();
    vm.runInContext(BRIDGE_JS, ctx);
    sandbox.document.activeElement = sandbox.document.body;
    sandbox.window.__nkForce();
    check('sin campo enfocado NO abre teclado vacio', api.calls.onFocus.length === 0, api.calls.onFocus.length);
    const input = makeEl('input', { type: 'text', value: 'abc' });
    sandbox.document.activeElement = input;
    sandbox.window.__nkForce();
    check('con campo enfocado abre con su valor', api.calls.onFocus.length === 1 && api.calls.onFocus[0].value === 'abc', api.calls.onFocus);
  }

  if (failures === 0) {
    console.log('PUENTE JS: TODOS LOS TESTS PASARON');
  } else {
    console.log('PUENTE JS: ' + failures + ' FALLOS');
    process.exit(1);
  }
}

run().catch((e) => {
  console.error('ERROR EJECUTANDO LOS TESTS:', e);
  process.exit(1);
});
