# ffta2-android-wrapper (v1.0.0)

![alt text](docs/graph.png)

Minimal Android app (a WebView) that loads the real `https://ffta2.dev` and injects, **before the game bundle loads**, a patch that takes down the *"Play on a PC"* screen and renders the desktop layout scaled to mobile.

> **Designed for:** Discord login + multiplayer (everything works because the app runs on the real origin `ffta2.dev`) + patch iteration **without a server or Node.js**: you edit `android-app/app/src/main/assets/patch.js`, build with `dev.bat run`, and the change travels inside the APK.
>
> **Includes:** floating virtual gamepad (AssistiveTouch-style) with D-pad + numeric keypad + right click, and a `.nds` ROM picker integrated into the game.

---

## Architecture (in 30 seconds)

```
┌──────────────────────────────────────────────────────────┐
│  Android App (WebView + GamepadOverlay)                  │
│                                                          │
│  1. The WebView requests https://ffta2.dev/              │
│  2. PatchWebViewClient intercepts ONLY the main HTML     │
│     (shouldInterceptRequest + isForMainFrame)            │
│  3. It injects <script>assets/patch.js</script>          │
│     right after <head>                                   │
│  4. Returns the patched HTML to the WebView              │
│  5. patch.js runs BEFORE the game bundle →               │
│     matchMedia patched + viewport 1280 + DPR capped      │
│                                                          │
│  6. GamepadOverlay draws on top of the WebView:          │
│     floating bubble + D-pad + numeric keypad             │
│     injecting real KeyEvents into the WebView            │
│                                                          │
│  Everything else (JS/CSS/WS/OAuth/ROM) goes directly to  │
│  ffta2.dev through the WebView, untouched.               │
└──────────────────────────────────────────────────────────┘
```

- Only the **main HTML document** of `ffta2.dev` is intercepted. JS, CSS, images, the `wss://server.ffta2.dev` WebSocket, and the Discord OAuth flow all flow **normally** through the WebView on the real origin → login and multiplayer stay intact.
- The patch lives **inside the APK**, in `assets/patch.js`. It's packaged on every build; no network, no cache, no server.
- **No Node.js, no patch-server, no files to download at runtime.**
- The **virtual gamepad** is 100% native (Kotlin + Canvas), it doesn't consume WebView FPS, and each button injects `KeyEvent`s with the correct `scanCode` (the game sees a PC keyboard).
- **Loading `.nds` ROMs** uses `WebChromeClient.onShowFileChooser()` to hook the game's *Choose ROM* button to Android's native picker.

---

## Requirements (one-time)

1. **Android Studio** (free, ~1 GB) — only to build the APK. Download: <https://developer.android.com/studio>
   - During installation, check "Android SDK" and "Android SDK Platform" (I recommend SDK Platform 34).
   - You don't need to create a project; you'll **open** the one already here.
2. **JDK 17** — Android Studio bundles it (`C:\Program Files\Android\Android Studio\jbr`). If not, `winget install Microsoft.OpenJDK.17`.
3. **adb (platform-tools)** — usually comes with Android Studio. If not, `winget install Google.PlatformTools`.
4. **Optional**: `dev.bat` (included convenience script) to build/install/open with a single command.
5. **Optional for web sandbox**: Node.js 18+ (`winget install OpenJS.NodeJS.LTS`) — only if you want to test the patch in desktop Chromium.

> **Node.js is no longer needed for the main flow.** You can uninstall it (`winget uninstall OpenJS.NodeJS.LTS`) and delete the `patch-server/` folder if you still have one.

---

## Getting started

### Quick path with `dev.bat` (recommended)

1. Connect the phone via **USB** with **USB Debugging** enabled (Settings → Developer options → USB debugging). Accept the "Allow debugging?" dialog on the phone.
2. From the project root:

```bat
dev.bat doctor      :: optional: checks Java, SDK, adb, and device
dev.bat run         :: builds + installs + opens the app
```

The app loads `https://ffta2.dev` with the injected patch → you see the real landing page, not "Play on a PC". Log in with Discord and play.

> No USB? On the same Wi-Fi, use `dev.bat pair` (once, with the "Wireless debugging" code) and then `dev.bat connect IP:PORT`.

### Manual path (Android Studio)

1. Android Studio → File → Open → select the `android-app/` folder.
2. Wait for Gradle to sync (the first time it downloads ~500 MB of SDK/Gradle).
3. Connect the phone via USB with USB Debugging enabled and accept the dialog.
4. Select your phone in the dropdown at the top and press ▶ Run.

The app opens and loads `ffta2.dev` with the patch.

Just want an APK to transfer to the phone? Build → Build Bundle(s)/APK(s) → Build APK(s) generates `app/build/outputs/apk/debug/app-debug.apk` (or `dev.bat apk`, which also copies it to `apk/ffta2-debug.apk`). Enable "Unknown sources" on the phone and install it.

### Log in with Discord and play

Press *Continue with Discord*. The WebView opens Discord's OAuth, returns to `ffta2.dev/auth/discord/callback`, the ffta2.dev server validates your session, and you're logged in. The multiplayer WebSocket connects directly to `wss://server.ffta2.dev`. Everything just like on PC.

### Load your `.nds` ROM

Inside the game, pressing *Choose ROM* opens Android's native file picker. Navigate to your `.nds` (or `.zip`) and select it. The game receives it via `<input type="file">` with no extra intervention.

> You need your legal copy of the Final Fantasy Tactics A2 ROM (US/EU). The app does not include or provide it.

### Virtual gamepad (GamepadOverlay)

When you open the app you'll see a **floating white bubble** (AssistiveTouch-style) on one side. It can be dragged and snaps to the nearest edge.

- **Double-tap the bubble** → activates gamepad mode.
- **Left panel**: movement D-pad (Q W E / A D / S) + *Esc* button top-left.
- **Right panel**: numeric keypad 1..9 + **right-click** button (fires `contextmenu` at the last touched point).
- **Bottom-center panel**: **X** button → returns to the bubble.
- **Classic / Modern switch**:
  - **Classic**: `WASD` to move, `E` to wait.
  - **Modern**: keyboard arrows to move, `W` to wait.
- The preference is saved in `SharedPreferences` ("gamepad").
- **Multitouch**: each finger is independent. Sliding across the D-pad changes direction without lifting (auto-repeat at 45 ms after a 450 ms delay).

Touches that **don't** land on a gamepad button pass through to the game, so you can touch the map/UI with the gamepad active.

### Native keyboard (v4.9.1) — Android's keyboard no longer opens in the game

Tapping a text field in the game (chat, search…) **does not open the Android IME** anymore: the app opens its own keyboard instead, 100% Kotlin, as a layer over the game. The look is the one from the discarded JS virtual keyboard of patch.js v4.9: night-blue palette, matching the floating gamepad and the ⚡ panel.

- The background is **dimmed**, and at the **top of the screen** sits a **text box** with what you type (field title, blinking caret, placeholder, n/max counter): a focused "writing mode" that never moves the game layout. The keyboard occupies the bottom.
- **Spanish QWERTY** with **ñ in the home row** and **3 layers** (`abc` / `?123` / `=\<`): long-press accents (á à ä â ã ª… — accent keys show a blue dot), ⇑ (tap = capitalize next letter, double tap = caps lock, shown by the line under the arrow), auto-repeating backspace, a hint line under the keys, and the blue **Enviar** key (full Enter: `keydown` → `change` → form `submit` → `keyup`, then closes; multiline fields get a newline key). Numeric/tel fields open straight on `?123`.
- Close it with the **✕** button, by tapping the dimmed background, with the **Back** gesture, or simply by tapping the game (focus loss). The field keeps its focus (no spurious blur). Text is written into the real field using the native-setter + `input` event trick, so **React sees it exactly as if you typed it**.
- **The system IME is locked out of the game** by three walls: `onCreateInputConnection()` returns `null`, `onCheckIsTextEditor()` returns `false`, and a **watchdog** in `MainActivity` closes it instantly if some Chromium/IME (GBoard/Samsung OneUI) still manages to open it.
- **Only on ffta2.dev**: the Discord OAuth login (another page inside the WebView) keeps using the system keyboard, which is needed there.
- See [GUIA-TECLADO-NATIVO.md](GUIA-TECLADO-NATIVO.md) for the technical details (JS bridge, IME blocking, color/size tuning).

---

## Iterating the patch (no server, no Node)

The entire patch lives in a single file:

```
android-app/app/src/main/assets/patch.js
```

Flow:

```bat
:: 1. edit android-app\app\src\main\assets\patch.js in your editor
:: 2. save
dev.bat run
:: → gradlew installDebug repackages the assets → new APK → installs → opens
```

Every `dev.bat run` rebuilds the APK with the current `patch.js`. `installDebug` replaces the installed APK, so the app runs the new JS. There's no cache involved — the patch is always served from the installed APK's `assets/`.

### Useful parameters in `patch.js`

```js
const CONFIG = {
  LAYOUT: 'desktop',        // 'desktop' (virtual monitor) or 'mobile' (game's native CSS)
  DESKTOP_WIDTH: 1920,      // virtual monitor width in CSS px
  DESKTOP_CSS: true,        // rewrites @media (pointer:coarse) in the CSSOM
  HOVER_STYLES: false,      // enables desktop :hover (not recommended on touch)
  LOCK_ZOOM: true,          // freezes scale (min=max, user-scalable=no)
  MAX_DPR: 1.0,             // devicePixelRatio cap (FPS fix, see below)
  STRIP_BLENDS: true,       // neutralizes mix-blend-mode (Mali mobile GPU fix)
  FRAME_CAP: 0,             // 0 = no limit; 30 = caps rAF at ~30 fps (experimental)
};
```

**FPS fix (v4.2)**: the game sizes its canvases as `cssPx * dpr`, and with the phone's real DPR (~2.8125) it creates ~180 MB textures and drops FPS. `MAX_DPR = 1.0` reduces that by 7.9×; since it's pixel art with `image-rendering: pixelated`, the visual loss is minimal. If the HUD looks too soft, try `1.25`.

**GPU fix (v4.2)**: `STRIP_BLENDS = true` neutralizes `mix-blend-mode` (the game's 2 canvases with `plus-lighter`), which forces the mobile compositor to create intermediate surfaces — very expensive on entry-level Mali GPUs (Galaxy A16 and similar).

**Experimental frame cap**: `FRAME_CAP = 30` limits `requestAnimationFrame` to give "stable 30" instead of 60 with drops to 15. ⚠️ If the game ties its logic to rAF, it could run at half speed; set it back to `0` if that happens.

If you suspect a change didn't land (due to a weird incremental build), force a clean rebuild:

```bat
dev.bat clean
dev.bat run
```

---

## Advanced debugging (see the game console from your PC)

The app calls `WebView.setWebContentsDebuggingEnabled(true)` in debug builds. Connect the phone via USB and open in Chrome on your PC:

```
chrome://inspect/#devices
```

(or `dev.bat inspect`, which generates the direct hyperlink). You'll see the ffta2 WebView → *inspect*. You have console, DOM, network, everything. The blue banner `[ffta2-wrapper] patch cargado` confirms the patch ran.

---

## Metrics tool (dev only)

To diagnose performance problems (e.g. **"combat starts smooth, FPS tank after a few minutes"**) without touching the APK or `patch.js`. The collector (`metrics.js`, at the project root) is **injected via Chrome DevTools Protocol** (the same channel `shot-html` uses) only while the command runs; in production it simply does not exist.

### Workflow

1. Connect the phone over USB (or Wi-Fi with `dev.bat connect`), open the game and load your save.
2. On the PC: `dev.bat metrics` (or `dev.bat metrics 2` for 2 s polling). You get one status line per cycle.
   - **v2 — viewport experiment**: `dev.bat metrics --vw 1280` forces a 1280 px CSS width (the page reloads itself at session start) to test whether the GPU memory leak shrinks with fewer pixels. It only lives while the command runs: Ctrl+C and everything is back to normal.
3. **Play and reproduce the problem.** Optional: `adb shell svc power stayon usb` to keep the screen on.
4. Mark key moments from **another** console: `dev.bat metrics-mark combat start`, `dev.bat metrics-mark fps drop`, etc.
5. When done: **Ctrl+C**. Everything is in `metric.log` (project root, JSON-lines, accumulates across sessions).
6. `dev.bat metrics-view` → timeline summary + automatic findings (FPS drop, memory growth, thermal throttling…).
7. **Hand the full `metric.log` to your AI** for deep analysis; every field is documented below.

> The session ends by itself if you close/minimize the app (minimize = quit). The command detects page reloads and dead renderers and recovers on its own.

### What each field means

**`js` samples** (one per ~5 s window, measured inside the page):

| Field | Meaning |
|-------|---------|
| `fps` / `f1` | Average window FPS and **worst full second** (sporadic dips) |
| `gp95` / `gmax` | 95th percentile and max inter-frame gap in ms (jank) |
| `rn` / `rms` / `rmx` | rAF callback count and total/max execution ms → if `rms` grows over time, **per-frame work is growing** |
| `lt` / `ltm` | Long tasks (>50 ms): count and total ms (main-thread stalls) |
| `hu` / `ht` / `hl` | JS heap used/total/limit in MB; steady growth = **JS leak** |
| `gc` | Major GCs detected in the window (sharp `hu` drops) |
| `dom` | Total DOM nodes (growth = DOM leak) |
| `cvn` / `cvmb` / `cvr` | Canvas count, backing-store MB (w·h·4) and whether any canvas **was resized** |
| `ts` / `ti` | Active setTimeout/setInterval (growth = timer leak) |
| `la` / `lr` / `ln` | Window add/removeEventListener + net (growth = listener leak) |
| `law` / `ltg` / `lte` | *(v2)* listeners added in the window, **top-3 by target** (`"canvas:210,document:12"`) and **by type** on window/document (`"pointermove:180"`) |
| `tc`/`td`/`tl` · `fc`/`fd`/`fl` · `rc`/`rd`/`rl` · `bc`/`bd`/`bl` · `pc`/`pd`/`pl` · `sc`/`sd`/`sl` · `vc`/`vd`/`vl` | *(v2)* WebGL objects accumulated **created/deleted/live** (textures, framebuffers, renderbuffers, buffers, programs, shaders, vertex arrays). `tl`/`fl` growing during combat = unreleased GL objects |
| `tx` / `txb` | *(v2)* `texImage2D` calls in the window and **estimated MB uploaded to the GPU** |
| `tsx` / `tsxb` / `tst` | *(v2)* same for `texSubImage2D`, plus `texStorage2D` calls |
| `g2` / `osc` | *(v2)* 2D contexts and `OffscreenCanvas` created |
| `wmb` / `wg` | Tracked WebAssembly memory in MB (the NDS emulator core!) and KB grown |
| `ib` / `ab` / `ac` / `gl` | Cumulative: `createImageBitmap`, `AudioBufferSourceNode.start`, `AudioContext`, WebGL contexts created |
| `wsn` / `wso` | Total / open WebSockets |
| `med` / `res` | `audio\|video` elements and `performance.getEntriesByType('resource')` entries |
| `vis` / `evs` | `visibilityState` and window events (visibility, `webglcontextlost`…) |
| `pf` | Last FPS from `patch.js`'s meter (cross-check) |

**`native` samples** (one per polling cycle, measured via adb):

| Field | Meaning |
|-------|---------|
| `pss` / `gfx` / `jav` / `nheap` | Total PSS, **Graphics (GPU)** memory, Java Heap and Native Heap in MB (`dumpsys meminfo`) |
| `cpu` / `cpuM` / `cpuR` / `cpuN` | *(v2)* real CPU % of **all** package processes via `/proc/<pid>/stat` deltas (`dumpsys cpuinfo` returned 0 % almost always on the A16), split into **main** vs **renderer** (sandboxed/privileged) process and process count. The % is relative to ONE core: above 100 is normal on an 8-core |
| `temp` | Battery temperature in °C (`dumpsys battery`) |
| `thm` | Thermal status if the device reports one (none/light/moderate/…) |
| `fmin` / `fmax` | Current per-core frequencies in kHz — **if `fmax` drops while `temp` rises, that's thermal throttling** |
| `janky` / `p95` | Janky frames and 95th percentile of the native UI (`dumpsys gfxinfo`) |

**Other lines:** `session` (device, pid, clock offset), `env` (initial snapshot: the patch's `canvasCheck()`, dpr, threads — handy to verify whether the DPR cap arrived in time), `ev` (events: `wasm-grow`, `js-error`, `webglcontextlost`, in-page marks) and `mark` (your manual marks).

### Quick interpretation

| Pattern in metric.log | Typical conclusion |
|-----------------------|--------------------|
| FPS drop + `fmax` falls + `temp` rises | **Thermal throttling** (chip protecting itself) |
| FPS drop + `hu`/`pss`/`dom`/`ts` keep growing | **Leak** (JS, DOM, timers or listeners) |
| FPS drop + `rms`/`lt` grow with stable memory | The game/emulator **accumulates per-frame work** |
| `gfx` grows non-stop | **GPU memory leak** (canvas/WebGL not released) |
| `gfx` grows **and** `tl`/`fl` grow | The GPU leak is **the game's own GL objects** (textures/framebuffers not released) |
| `gfx` grows but `tl`/`fl` stable | Accumulation **inside the renderer** (Chromium raster/texture cache), not the game's — try `--vw` to cut pixels |
| Huge `txb` per window with stable live counts | **Texture churn**: the game keeps re-uploading textures |
| `cpuM`/`cpuR` grow over time | CPU cost is rising (main = wrapper, renderer = game) |
| Repeated `wg` > 0 / `wmb` grows | The emulator grows its **WASM memory** (game state) |
| `webglcontextlost` in `ev` | The GPU killed the context (GPU memory exhausted) |

---

## How the bypass works

`ffta2.dev` blocks mobile with ONE client-side condition:

```js
if (matchMedia('(pointer: coarse)').matches &&
    matchMedia('(max-width: 63.98rem) and (pointer: coarse)').matches) {
    show "Play on a PC";   // and the game doesn't load
}
```

The patch:

1. Overrides `window.matchMedia` so that any query with `pointer: coarse` returns `matches: false` and any `pointer: fine` returns `true`.
2. Rewrites the `@media (pointer: coarse)` rules in the game's CSS via the CSSOM → the WebView's CSS engine also sees a "non-touch" pointer.
3. Forces `width=1920` in the viewport meta so the game's CSS renders as on a monitor and the browser shrinks it to fit the phone.
4. Caps `devicePixelRatio` and `mix-blend-mode` to keep FPS up on entry-level phones.

It doesn't touch the `userAgent` (it only pins it to Chrome desktop in WebSettings), doesn't touch the server, doesn't break OAuth or the WS.

---

## `dev.bat` commands

### Build / install

| Command    | Description                                                     |
|------------|-----------------------------------------------------------------|
| `run`      | Builds + installs + opens the app on the phone **(the everyday one)** |
| `build`    | Builds the debug APK                                            |
| `install`  | Builds + installs (without opening)                             |
| `release`  | Builds the release APK                                          |
| `apk`      | Builds and copies the APK to `.\apk\ffta2-debug.apk`            |
| `clean`    | `gradlew clean`                                                 |
| `uninstall`| Uninstalls the app from the phone                               |

### App on the phone

| Command     | Description                                                    |
|-------------|----------------------------------------------------------------|
| `launch`    | Opens the app                                                  |
| `stop`      | Closes the app                                                 |
| `restart`   | Closes and reopens (reloads the page)                          |
| `logs`      | Logcat for your app only (Ctrl+C to exit)                      |
| `logs-all`  | Full logcat with optional filter: `dev.bat logs-all chromium`  |
| `inspect`   | Opens `chrome://inspect/#devices` (Chrome/Edge) to debug the WebView |
| `shot`      | Screenshot → `.\screenshot\screenshot-YYYYMMDD-HHMMSS.png`     |
| `shot-html` | Dumps HTML+CSS+JS of the viewport (via CDP over adb) → `.\screenshot\html-<stamp>\` with `context.md` ready for an LLM |
| `clear`     | Clears the app's data (Discord session, storage, etc.)         |

### Device

| Command            | Description                                           |
|--------------------|-------------------------------------------------------|
| `devices`          | Lists adb devices                                     |
| `pair`             | Pairs over Wi-Fi (Wireless debugging → code)          |
| `connect IP:PORT`  | Connects over Wi-Fi                                   |
| `disconnect`       | Disconnects Wi-Fi devices                             |

### Web sandbox (Playwright, `web-sandbox\`)

| Command                 | Description                                                 |
|-------------------------|-------------------------------------------------------------|
| `sandbox`               | Starts the sandbox (`npm start`; runs `npm install` if missing). Accepts args: `dev.bat sandbox --shot` |
| `shot-html-desktop`     | Dumps DOM+CSS+JS of `ffta2.dev` in desktop Chromium (Playwright) with `patch.js` injected. Useful for iterating without a phone |

### Performance metrics (dev only; does **not** touch the APK or `patch.js`)

| Command         | Description                                                  |
|-----------------|--------------------------------------------------------------|
| `metrics`       | Records FPS/jank/JS heap/canvas/PSS/CPU/temperature to `metric.log` while you play. Ctrl+C to stop. Optional: polling seconds (2–30): `dev.bat metrics 2`. **v2**: live GL textures/framebuffers, MB uploaded to GPU, listeners by target, main/renderer CPU. Viewport experiment: `dev.bat metrics --vw 1280` (reloads the page; lives only for this session) |
| `metrics-mark`  | Writes a timestamped event into `metric.log`, from **another** console while `metrics` runs: `dev.bat metrics-mark combat start` |
| `metrics-view`  | Summary + automatic findings for the last session (all of them: `dev.bat metrics-view all`) |

See [Metrics tool](#metrics-tool-dev-only) below.

### Other

| Command  | Description                                     |
|----------|-------------------------------------------------|
| `doctor` | Checks Java, SDK, adb, and device               |
| `help`   | This help                                       |

---

## Common issues

| Symptom | Cause / fix |
|---------|-------------|
| The app opens but ffta2.dev looks "blank" / unpatched | Check `chrome://inspect` and look for the `[ffta2-wrapper] patch cargado` banner in the console. If it's not there, the HTML wasn't intercepted: verify that `PatchWebViewClient.shouldInterceptRequest` receives `isForMainFrame=true` for `ffta2.dev`. |
| "Play on a PC" still appears | The patch wasn't injected in time. Same check as above. If the banner appears but the gate also does, edit `patch.js` and confirm the `pointer: coarse` regex matches what the game queries. |
| I changed `assets/patch.js` and don't see the change | `dev.bat clean` and `dev.bat run` to force a full rebuild. `dev.bat run` alone repackages, but a weird incremental build might reuse the APK. |
| Discord: "Invalid redirect_uri" | This shouldn't happen (the app loads the real origin `ffta2.dev`). If it does, something intercepted the OAuth flow — verify that `shouldInterceptRequest` only touches the main frame of `ffta2.dev` (it already does). |
| Session cookies don't persist across launches | `CookieManager.setAcceptCookie(true)` is already set. On Android 11+, cookies survive app reinstalls. |
| Cleartext traffic not permitted | Not applicable: the app only speaks HTTPS with `ffta2.dev`. `usesCleartextTraffic="true"` is in the Manifest just in case, but there's no plain HTTP anymore. |
| Text in portrait is too small | In `patch.js`, lower `DESKTOP_WIDTH` to `1024`. Or pinch to zoom (`maximum-scale=4` with `LOCK_ZOOM: false`). |
| Low FPS on entry-level (Galaxy A16, Mali-G52) | Verify that `MAX_DPR: 1.0` and `STRIP_BLENDS: true` are active in `patch.js`. Run `__ffta2Patch.canvasCheck()` in the `chrome://inspect` console mid-game: if the backing/CSS ratios come out ~2.8, the DPR cap didn't land in time (clean rebuild). |
| FPS degrading over time (fine at first, worse after minutes) | Record a session with `dev.bat metrics` (see [Metrics tool](#metrics-tool-dev-only)), mark combat start with `metrics-mark` and hand `metric.log` to your AI: it tells apart thermal throttling, memory leaks, GPU texture leaks or per-frame work buildup. |
| Zoom activates on its own with quick taps | Already disabled in `MainActivity` (`setSupportZoom(false)`) and in `patch.js` (`LOCK_ZOOM: true`). |
| The "Choose ROM" button doesn't respond | `MainActivity` already implements `WebChromeClient.onShowFileChooser()`. If it fails, try `dev.bat clear` and restart. |
| I don't have Android Studio | Build once on any machine, transfer `app-debug.apk` to the phone, and install it. Or use `dev.bat apk` to generate the APK. |
| `dev.bat` says "No encuentro un JDK compatible" | Install JDK 17: `winget install Microsoft.OpenJDK.17`. Or open Android Studio once so its JBR gets registered. |
| `dev.bat` says "No encuentro adb" | `winget install Google.PlatformTools`. Or install Android Studio, which includes it. |

---

## Project structure

```
ffta2-android-wrapper/
├── README.md                   ← this file
├── dev.bat                     ← wrapper for dev.ps1 (double-click / console)
├── dev.ps1                     ← CLI: build, install, run, logs, shot, shot-html, metrics…
├── apk/
│   └── ffta2-debug.apk         ← (generated by "dev.bat apk")
├── screenshot/                 ← PNG screenshots and HTML+CSS+JS dumps
├── android-app/                ← open it in Android Studio if you prefer the GUI
│   ├── settings.gradle
│   ├── build.gradle
│   ├── gradle.properties
│   ├── gradlew / gradlew.bat
│   ├── gradle/wrapper/
│   │   ├── gradle-wrapper.jar
│   │   └── gradle-wrapper.properties
│   └── app/
│       ├── build.gradle
│       └── src/main/
│           ├── AndroidManifest.xml
│           ├── assets/
│           │   └── patch.js                ← THE PATCH (editable, single file)
│           ├── java/com/ffta2/wrapper/
│           │   ├── MainActivity.kt         ← WebView + ROM picker + window setup
│           │   ├── PatchWebViewClient.kt   ← intercepts HTML + injects patch.js
│           │   ├── GamepadOverlay.kt       ← floating virtual gamepad (Canvas + KeyEvents)
│           │   ├── KeyboardSupport.kt      ← KeyboardWebView (blocks the IME in-game)
│           │   └── NativeKeyboard.kt       ← native keyboard v4.9.1 (layer + JS bridge)
│           └── res/values/strings.xml
└── web-sandbox/                ← Playwright (Chromium) replica of PatchWebViewClient
    ├── package.json
    ├── sandbox.js              ← interactive mode / --shot
    ├── shot-html-desktop.js    ← dumps DOM+CSS+JS to ../screenshot/html-desktop-*
    └── inject.test.js          ← unit test for the HTML injection
```

`patch-server/` and any Node.js dependency have been removed from the main flow. If you had an old copy of the project, delete it.

---

## Credits

**All the credit for adapting the original game to the browser belongs to floodvalve, the author of [ffta2.dev](https://ffta2.dev).** The game client, its multiplayer and everything you actually play is their work.

This project (`ffta2-android-wrapper`) is only an unofficial Android wrapper around their site: it does not contain, copy or redistribute the game. It just loads the real `https://ffta2.dev` in a WebView and adapts how it is presented on a phone (layout, virtual gamepad, native keyboard). Without their work, none of this would exist, so please support the original project.

The original game, *Final Fantasy Tactics A2: Grimoire of the Rift*, was developed and published by Square Enix for the Nintendo DS; all rights to it belong to its respective owners.

---

## Legal / game notes

- You need your `.nds` ROM of Final Fantasy Tactics A2 (US/EU) to unlock the game content, same as on PC. The app does not include or provide it.
- This is a browser wrapper to access `ffta2.dev` from a device the game doesn't officially support. It doesn't modify the game or grant any advantages; it only changes how your device presents itself to the client's CSS/JS.