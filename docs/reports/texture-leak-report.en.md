# Report: WebGL texture memory leak in ffta2.dev (mobile)

**Date:** 2026-12-08
**Audience:** ffta2.dev developers
**Summary:** During battles the game creates WebGL textures and, in the measured sessions, never deletes them. GPU memory grows until the renderer slows to a crawl and can die. This report gives the measurements, what is and is not proven, and suggested fixes. We do not have the game's source code, so the fixes are proposals to verify on your side.

---

## 1. Environment

| Item | Value |
|---|---|
| Device | Samsung Galaxy A16 (SM-A165M), 4 GB RAM, Android 14 |
| Client | Android app with a WebView loading `https://ffta2.dev` (real origin) |
| Page | 1920×886 CSS px layout, `devicePixelRatio` capped to 1 by our wrapper |
| Measurement | Page-side counters wrapping `WebGLRenderingContext` / `WebGL2RenderingContext` prototype methods, plus native `dumpsys meminfo` / `gfxinfo` every 5 s |
| Sessions | Two independent sessions: 232 s and 417 s, each with a full battle |

The wrapper only caps DPR and neutralizes `mix-blend-mode`. It does not touch texture creation or deletion.

## 2. Observed behaviour

### 2.1 Texture lifecycle counters (cumulative, as seen from the page)

| | Session A (232 s) | Session B (417 s) |
|---|---|---|
| `createTexture` calls | 131 | 138 |
| `deleteTexture` calls | 17 | 16 |
| Textures alive at end | 114 | 122 |
| Peak GPU memory (`gfx`) | 1,282 MB | 1,474 MB |
| Peak process PSS | 1,398 MB | 1,586 MB |
| Min FPS in a window | 0 | 1 |

- In session A, `deleteTexture` was called **0 times** during the first 195 s of combat. All 17 deletions happened only when the battle was closed.
- During combat, alive textures grew from about 25 to 114–122, roughly one new texture every 2–4 seconds.
- After leaving the battle, about 97 textures stayed alive in the menu and carried into the next battle (they were still counted when the second battle started).

### 2.2 Correlation with GPU memory

- Correlation between GPU memory (`gfx`) and alive textures: **r ≈ 0.89** (41 paired samples, session A).
- Linear fit during combat: **about 9 MB of GPU memory per alive texture** (session B).
- 1920×886×4 bytes = 6.8 MB. With a full mip chain (×1.33) that is about 9.1 MB. This matches the slope, which suggests each leaked texture is a full-screen-sized layer. **This is a hypothesis, not proven.**
- The menu plateau after leaving a battle (about 650 MB) matches 97 × 6.8 MB.

### 2.3 Symptoms

- GPU memory reaches roughly 1.2–1.5 GB on a 4 GB device.
- FPS is stable at 53–59 for the first minutes of combat, then drops: 32, 26, 18, 11 FPS in session B, then partly recovers when memory falls.
- In session A the last frames showed a single `requestAnimationFrame` callback of 4.4 s and a gap of about 4.9 s between frames. The renderer then stopped responding.
- Several consecutive battles would stack the surviving textures and reach the same wall sooner.

### 2.4 What was ruled out

| Candidate | Evidence |
|---|---|
| JS heap leak | Heap flat at about 13–61 MB, 0 GC events in window |
| WebAssembly memory growth | 0 `memory.grow` events |
| Framebuffers / renderbuffers | 0 created |
| Buffers, programs, shaders | Constant (5 / 5 / 10) |
| Thermal throttling | 34–36 °C, stable CPU frequency |
| Texture data uploaded via `texImage2D` | Only about 47–51 MB uploaded in total, a small fraction of the growth |
| Upload via `texSubImage2D`, `texStorage2D/3D`, `texImage3D`, `copyTexImage2D`, `copyTexSubImage2D` | All counters 0 |
| 2D contexts, OffscreenCanvas, ImageBitmap | 0 |

## 3. What is proven and what is not

**Proven by the measurements:**
- Textures are created continuously during combat and almost never deleted until the battle is closed.
- Some textures survive battle close and persist in the menu.
- GPU memory tracks the number of alive textures closely.

**Not proven (needs your source code to confirm):**
- Which code path creates these textures (per-frame effect, layer, off-screen render target, screenshot/transition, etc.).
- The reason they hold about 9 MB each. The full-screen-layer explanation fits the numbers but the content upload is invisible to our counters (only about 4% of the growth is visible through `texImage2D`). The textures may be filled through a path we do not observe, for example a Worker, a context created before our instrumentation, or `OffscreenCanvas` transferred to a worker.
- Whether `deleteTexture` is missing entirely or the textures are being replaced while references are kept.

## 4. Suggested fixes

1. **Pair every `createTexture` with a `deleteTexture`.** Audit where textures are created during combat (about one every 2–4 s) and release them when the effect, layer or scene that owns them ends.
2. **Reuse instead of recreate.** If a full-screen texture is created per transition or effect, keep a small pool and re-upload into the same texture (`texSubImage2D`) or render into a fixed render target.
3. **Clean up at battle end and at scene change.** Ensure no texture, framebuffer or canvas created for a battle survives return to the menu. After leaving a battle, the alive texture count should return to the count it had before the battle (about 25 in our measurements).
4. **Release large textures eagerly.** After copying a texture's content to its final destination, delete it (or call `gl.deleteTexture` and null the reference so it can be collected).
5. **Add a debug counter.** Track `created − deleted` per texture purpose and log it in development. A steadily growing count points directly to the leak site.
6. **Quality option for mobile (optional).** Mobile GPUs hit the memory wall much sooner than desktops. A lower internal render resolution as a setting would help, but it must be done inside the game: our attempt to shrink `canvas.width/height` from the outside made the game scale its map incorrectly, because the game reads the canvas size to compute its own camera/scale. This is only useful context for you, not a request to support our wrapper.

## 5. How to reproduce

1. Open the game in Chrome DevTools (desktop, or remote debugging for Android) and enter a battle.
2. Wrap the creation and deletion of textures, for example:

```js
const P = WebGL2RenderingContext.prototype;
let created = 0, deleted = 0;
const c = P.createTexture, d = P.deleteTexture;
P.createTexture = function () { created++; return c.apply(this, arguments); };
P.deleteTexture = function (t) { deleted++; return d.call(this, t); };
setInterval(() => console.log('alive textures:', created - deleted), 5000);
```

   Wrap `WebGLRenderingContext.prototype` as well if the game uses WebGL1. This must run before the game creates its context (for example from a DevTools snippet on load or an extension at document start).
3. Play a battle and watch the alive count grow during combat, and stay high after returning to the menu.
4. Spector.js or Chrome's GPU memory tools can show which textures are alive and their dimensions, which should identify the creation site directly.

## 6. Limitations of this report

- Measurements come from one device model (Samsung Galaxy A16, Android 14, WebView) and two sessions.
- Counters only see calls made from the main page. Anything done in a Worker is not observed.
- GPU memory figures come from the Android `dumpsys` tool and include all GPU memory of the app, not only textures. The attribution to textures rests on the correlation and slope above.

*Raw logs (JSON lines, 5-second samples) are available on request.*
