# Proposal: first-class mobile support for ffta2.dev

> **Audience:** the author/maintainer of ffta2.dev
> **Goal:** make the site playable on phones *natively*, so that unofficial wrappers no longer need to inject scripts to work around the site.
> **Hard constraint:** **desktop behavior must not change in any way.** Every change below is gated to touch-primary devices (or to an explicit user setting).

---

## 1. TL;DR

I maintain a small Android wrapper (a plain `WebView` pointing at `https://ffta2.dev/`). To make the game usable on a phone, the wrapper injects a ~500-line script (`patch.js`) **before** your bundle runs. That script exists only to work around a handful of things the site does on mobile:

| # | What `patch.js` has to do today | Why | Proposed native fix (this document) |
|---|---|---|---|
| 1 | Spoof `matchMedia('(pointer: coarse)')` → `false` | The "Play on a PC" gate blocks phones | Replace the hard gate with a soft, dismissible warning (§4.1) |
| 2 | Rewrite ~16 `@media (pointer: coarse)` rules in the CSSOM | Layout is chosen by *pointer type*, so a phone gets a stacked/100%-width layout even at a wide viewport | Choose layout by *viewport*, use `pointer: coarse` only for touch affordances (§4.2) |
| 3 | Force a virtual 1920 px-wide viewport via `<meta viewport>` | Map zoom/camera depend on viewport size; on a 1280 px viewport the whole room fits and looks tiny | Expose map zoom / UI scale as proper settings, with a mobile-aware default (§4.3) |
| 4 | Lock zoom (`user-scalable=no`, min/max scale) | Rapid taps trigger the browser's double-tap zoom | `touch-action: manipulation` (CSS only) (§4.4) |
| 5 | Cap `devicePixelRatio` to 1.0 | Canvases are sized `cssPx × dpr`; at dpr 2.81 that is ~7 canvases of 3748×1730 (~180 MB of GPU textures) | Cap the *render* resolution on touch devices; add a quality setting (§4.6) |
| 6 | Strip `mix-blend-mode` | Two `plus-lighter` canvases force expensive intermediate compositing on mobile GPUs | "Reduced effects" mode on mobile (§4.7) |
| 7 | (Experimental) cap `requestAnimationFrame` | Phones can't hold 60 fps; "stable 30" beats "60 with drops to 15" | Fixed-timestep logic + optional frame limit (§4.8) |
| 8 | *(native Kotlin layer)* on-screen gamepad that injects keyboard events | There are no touch controls | Built-in touch controls in the web app (§4.9) |
| 9 | *(native)* Margin so buttons aren't hidden under rounded screen corners | No safe-area handling | `env(safe-area-inset-*)` (§4.5) |

If the items above are addressed, **the wrapper's patch script can be deleted** and the wrapper shrinks to "a WebView that opens your URL" — or disappears entirely in favor of an installable PWA (§4.11).

---

## 2. Context and what I observed

This is what I measured from the page as served to the wrapper (HTML + CSS) and from the running game. I did not have access to your source, so please treat the "why" as my best inference and correct me where I'm wrong.

- **Gate:** the game checks `matchMedia('(pointer: coarse)')` and shows *"Play on a PC"*.
- **CSS:** the stylesheet contains about 16 `@media (pointer: coarse)` rules (banner collapses to one column, `.chat { width: 100% }`, `html { position: fixed }`, clan/inventory to one column, …). Even when the page is given a 1280 px-wide viewport, the CSS engine still evaluates the *real* touch pointer, so the "mobile" layout wins.
- **Sizing:** the UI is `rem`-based with a JS-set `--ui` custom property (observed `0.7` on both desktop and phone) and a `--dpr` custom property. The lobby canvas is sized in `rem` to the viewport (e.g. `114.286rem × 52.77rem` ≈ 1280×591 CSS px).
- **Canvas memory:** with the real phone `devicePixelRatio` (2.8125) the game creates about **7 canvases of ~3748×1730**, two of them with `mix-blend-mode: plus-lighter`. That is the main reason frame rate collapses on mid-range phones (Mali-class GPUs).
- **Camera / zoom:** on a 1280 CSS px-wide viewport the whole lobby room fits on screen and looks small; on a ~1900 px-wide desktop window the map is drawn larger and the camera follows the character. When the wrapper presents a **1920 px virtual viewport**, the phone reproduces the desktop behavior exactly (same proportions, same camera). So the map zoom appears to be derived from viewport size.

With `DESKTOP_WIDTH = 1920`, `MAX_DPR = 1.0`, blends stripped and zoom locked, the game is fully playable on a phone. The remaining gap is **touch input**, which the wrapper currently solves natively (§4.9).

---

## 3. Design principles (so desktop is never affected)

1. **Gate everything on a single, strict "touch-primary" test**, not on `any-pointer` (which is true on touch laptops):

   ```js
   // true on phones/tablets, false on desktops AND touch-screen laptops
   export const isTouchPrimary =
     matchMedia('(pointer: coarse)').matches && matchMedia('(hover: none)').matches;
   ```

2. **Let the user override it** with a setting: `Layout: Auto / Desktop / Mobile`. `Auto` uses `isTouchPrimary`. This also covers tablets, Chromebooks and foldables.
3. **Additive CSS only** where possible: `@media (pointer: coarse) and (hover: none) { … }` blocks, `touch-action`, `env()` — these are no-ops on desktop.
4. **No change to defaults on desktop.** Every new setting defaults to today's behavior when `isTouchPrimary` is false.

---

## 4. Detailed proposals

### 4.1 Replace the "Play on a PC" hard gate

**Today:** phones are blocked.
**Proposal:** gate on *capability*, not on pointer type.

- Show a dismissible notice ("Best played with a keyboard — continue anyway") instead of blocking.
- If you need a real block, base it on actual requirements (WebGL/WASM support, available memory), not `pointer: coarse`.
- Optionally honor `?mobile=1` / a stored setting so power users can force-enable it.

### 4.2 Choose layout by viewport, not by pointer type

**Today:** `@media (pointer: coarse)` flips the layout (single-column banner, full-width chat, `position: fixed` on `html`, …) regardless of how much room there is.
**Proposal:**

- Move *layout* decisions to width/height breakpoints (`@media (max-width: …)`), the same breakpoints you already use for small windows.
- Keep `pointer: coarse` **only** for touch affordances (bigger hit targets, no hover-dependent UI).
- Provide a real compact layout for genuinely small viewports, or rely on §4.3 (scaled desktop layout) so phones simply get the desktop layout.

### 4.3 Map zoom and UI scale as explicit settings

**Observation:** the lobby camera/zoom behaves differently at 1280 vs ~1900 CSS px of viewport width, and UI size is tied to `--ui` (0.7).
**Proposal:**

- Add two independent settings: **UI scale** (drives `--ui`) and **Map zoom**.
- On touch-primary devices, derive the default zoom from a *virtual desktop resolution* (e.g. target a logical width of ~1600–1920 px) rather than raw CSS px, so a phone looks like a desktop window.
- Pixel-art friendly: keep integer zoom steps and `image-rendering: pixelated`.

This removes the need for any wrapper to fake a 1920 px viewport via `<meta name="viewport">`.

### 4.4 Stop double-tap zoom (CSS only)

**Today:** the wrapper freezes the viewport scale (`user-scalable=no`, `minimum-scale=maximum-scale`) because rapid taps trigger double-tap zoom.
**Proposal (preferred, accessible, no meta change):**

```css
html, body { touch-action: manipulation; overscroll-behavior: none; }
/* only if the game implements its own pan/drag gestures on the canvas: */
canvas { touch-action: none; }
```

`touch-action` affects touch input only → **no effect on desktop**.

### 4.5 Safe areas (rounded corners / notch)

Buttons at the screen edge get hidden under rounded corners and cutouts.

```html
<meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover">
```

```css
.top-bar, .side-buttons {
  padding-left:  max(var(--pad, 8px), env(safe-area-inset-left));
  padding-right: max(var(--pad, 8px), env(safe-area-inset-right));
}
```

`env(safe-area-inset-*)` is `0` on desktop → no change.

### 4.6 Cap render resolution on touch devices

**Today:** canvases are sized `cssPx × devicePixelRatio` and `--dpr` is set from the real value.
**Proposal:** introduce a render-scale cap, applied only on touch-primary devices:

```js
const MAX_RENDER_DPR = isTouchPrimary ? 1 : Infinity;   // desktop unchanged
export const renderDpr = () => Math.min(window.devicePixelRatio || 1, MAX_RENDER_DPR);
```

- Use `renderDpr()` wherever you size canvases and set `--dpr`; recompute on `resize`/DPR change.
- The art is pixel-art with `image-rendering: pixelated`, so the visual loss at dpr 1.0 is small.
- Add a **Graphics quality** setting (Low = 1.0, Medium = 1.5, High = native) with a mobile default of Low/Medium.

Measured effect in my tests: 7.9× fewer pixels than native dpr on a Galaxy A16.

### 4.7 "Reduced effects" mode (blend modes)

Two canvases use `mix-blend-mode: plus-lighter`. On tile-based mobile GPUs each non-`normal` blend forces an intermediate surface.

- On touch-primary devices default to **Reduced effects**: `mix-blend-mode: normal` for those layers.
- Better: draw the additive glow *inside* the canvas (`ctx.globalCompositeOperation = 'lighter'` or GL blend func) instead of using CSS compositing; that keeps the look and removes the cost.

### 4.8 Frame pacing

Phones that can't hold 60 fps feel better at a stable 30.

- Decouple game logic from `requestAnimationFrame` using a **fixed timestep** so a lower render rate doesn't slow the game:

  ```js
  const STEP = 1000 / 60;
  let acc = 0, last = performance.now();
  function frame(t) {
    acc += Math.min(t - last, 100); last = t;
    while (acc >= STEP) { update(STEP); acc -= STEP; }
    render();
    requestAnimationFrame(frame);
  }
  requestAnimationFrame(frame);
  ```

- Then expose an optional **Frame limit (30 / 60 / unlimited)** setting.
- I tried capping `requestAnimationFrame` from outside as an experiment, but it's unsafe precisely because logic appears to be tied to the frame callback — so this has to be done inside the game.
- A built-in FPS/diagnostics overlay (e.g. `?debug`) would make tuning much easier for everyone.

### 4.9 Built-in touch controls (the big one)

Today there are no touch controls. The wrapper provides a **native on-screen gamepad that injects real keyboard events**. This is the UX I converged on and would suggest you implement in the web app (HTML/CSS overlay, shown only when `isTouchPrimary` or when the user enables it):

**Activation**
- A small floating white circle ("assistive touch" style): draggable, snaps to the nearest screen edge, fades when idle, remembers its position.
- **Double-tap** it to open the controller; a small **✕** button at bottom-center closes it.

**Layout (landscape)**
- **Left:** movement cross, plus `Q`, the *wait* key, and `Esc` (top-left).
- **Right:** `1`–`9` as a 3×3 numeric pad, plus a tall **right-click** button.
- A small **Classic / Modern** switch, to match the game's own control scheme:

  | | Classic | Modern |
  |---|---|---|
  | Move | `W` `A` `S` `D` | Arrow keys |
  | Wait | `E` | `W` |

  (The in-game keyboard-binding screen already shows this mapping; the touch buttons should follow whatever bindings the user has configured.)

**Ergonomics that mattered in practice**
- ~50 dp buttons with ~6 dp gaps; hit-testing with half-gap slop so gaps don't lose touches.
- Semi-transparent when idle, brighter when pressed; haptics (`navigator.vibrate(10)`).
- **True multitouch:** each finger is independent (move + hit a skill at the same time).
- **Slide between directions** without lifting the thumb.
- **Auto-repeat** on movement keys like a physical keyboard (≈450 ms delay, then ≈45 ms).
- Taps **outside** the buttons pass through to the game (map interaction keeps working).
- Respect safe areas (§4.5); release all keys on `visibilitychange`/`blur` so the character never keeps walking.
- Call your input handler directly (no need to synthesize `KeyboardEvent`s).

### 4.10 Right-click and hover on touch

The game uses right-click (e.g. duel/context actions) and hover-driven state (cursor changes such as the "over-duel" cursor class). Touch has neither.

- **Long-press** (~400 ms) on a target ⇒ same as right-click / `contextmenu`.
- Also provide an on-screen **Right-click** button that acts on the last selected/pressed target (this is what the wrapper does).
- Update hover/"cursor target" state on `pointerdown`/`pointermove` for `pointerType === 'touch'`, since there is no hover.
- Prefer Pointer Events over mouse-only events everywhere.

### 4.11 PWA, fullscreen and orientation (makes the wrapper optional)

- Add a **Web App Manifest** (`display: "fullscreen"`, `orientation: "landscape"`, icons, `theme_color`) so players can "Add to Home screen" — no wrapper needed.
- Optional **Fullscreen** button (Fullscreen API) and `screen.orientation.lock('landscape')` once fullscreen.
- If you ever want a Play Store presence, a **Trusted Web Activity** can wrap the PWA with essentially zero custom code.
- Use `100dvh`/`100svh` instead of `100vh` and avoid `html { position: fixed }` hacks for mobile browser chrome.

### 4.12 ROM file picker

On some Android WebViews the `accept=".nds,.zip,…"` attribute isn't honored (`.nds` is not a valid MIME type), and the picker shows nothing selectable. Consider also accepting generic types (`application/octet-stream`, `application/zip`) or offering a fallback picker with no `accept` filter.

---

## 5. Suggested rollout

**Phase 0 — low risk, small diffs (a day or two)**
- §4.4 `touch-action: manipulation`
- §4.5 safe-area padding + `viewport-fit=cover`
- §4.1 soft gate ("continue anyway")

**Phase 1 — performance and layout**
- §4.6 render-DPR cap + quality setting
- §4.7 reduced-effects mode
- §4.2 layout by viewport / `Layout: Auto/Desktop/Mobile`
- §4.3 UI scale + Map zoom settings

**Phase 2 — touch UX**
- §4.9 touch controls overlay (+ Classic/Modern)
- §4.10 long-press = right-click, touch-friendly hover
- §4.8 fixed timestep + frame limit

**Phase 3 — distribution**
- §4.11 PWA manifest (and optionally a TWA)

---

## 6. Acceptance checklist

**Desktop — must be identical to today**
- [ ] No visual/layout difference at common desktop sizes (1280, 1440, 1920, 2560) at dpr 1, 1.25, 1.5 and 2.
- [ ] Touch-screen laptops (mouse + touch) keep the desktop experience.
- [ ] No new UI appears unless the user enables it.
- [ ] Performance unchanged (frame time, memory).

**Mobile (landscape phone)**
- [ ] Game loads without the "Play on a PC" block.
- [ ] Lobby looks and behaves like desktop (same camera/zoom behavior).
- [ ] No accidental browser zoom when tapping quickly.
- [ ] HUD buttons are not hidden by rounded corners/notches.
- [ ] Stable frame rate on a mid-range device (e.g. Galaxy A16-class).
- [ ] All actions reachable with touch: move, wait, Q, Esc, 1–9, right-click.
- [ ] Taps on the map still work with the controller visible.

---

## 7. How I can help

- I can share my full `patch.js`, the native gamepad implementation and the measurements (canvas sizes, FPS before/after) as reference.
- I'm happy to test any build/branch on a real phone and report back.
- Once the items above ship, I'll delete the wrapper's patch logic and point users to the native experience.

Thanks for the game and for considering this!

---

### Appendix — values the wrapper currently uses

| Setting | Value | Meaning |
|---|---|---|
| Virtual viewport width | `1920` | Phone is presented as a 1920 px-wide window (camera/zoom match desktop) |
| `MAX_DPR` | `1.0` | Render scale cap on the phone (native is 2.8125) |
| Blend modes | stripped | `mix-blend-mode` forced to `normal` |
| Zoom | locked | `user-scalable=no`, min = max scale |
| Pointer media queries | `coarse → none` | Forces desktop CSS branch |
| Controller | native | Classic: WASD + `E`; Modern: arrows + `W`; plus `Q`, `Esc`, `1`–`9`, right-click |
