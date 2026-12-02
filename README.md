# ffta2-android-wrapper

App Android mínima (un WebView) que carga `https://ffta2.dev` real e inyecta, **antes de que cargue el bundle del juego**, el parche que derriba la pantalla *"Play on a PC"* y renderiza el layout de escritorio escalado al móvil.

> Diseñado para: **login con Discord** + multiplayer (todo funciona porque la app está sobre el origen real `ffta2.dev`) + iteración del parche desde tu PC por Wi-Fi (editas `patch.js` y refrescas la app, **sin recompilar**).

---

## Arquitectura (en 30 segundos)

```
┌─────────────┐        1. GET https://ffta2.dev/         ┌──────────────┐
│  Tu PC      │ ◀────────────────────────────────────── │  App Android │
│             │                                          │  (WebView)   │
│ patch-server│   2. la app descarga el HTML de ffta2.dev │              │
│ (Node :8787)│      con las cookies del WebView,         │              │
│             │      le inyecta <script>patch.js</script> │              │
│ ▲ patch.js  │      al principio de <head>, y se lo      │              │
│   (editable)│      devuelve al WebView.                 │              │
│             │                                          │              │
│             │   3. El WebView carga ese HTML. patch.js  │              │
│             │      corre ANTES que el bundle →          │              │
│             │      matchMedia parcheado + viewport 1280 │              │
│             │                                          │              │
│             │   4. Todo lo demás (JS/CSS/WS/OAuth) va   │              │
│             │      directo a ffta2.dev por el WebView.  │              │
└─────────────┘                                          └──────────────┘
        ▲                                                          │
        │  la app pide http://<IP-PC>:8787/patch.js                │
        │  (solo el HTML principal; fresco en cada carga)          │
        └──────────────────────────────────────────────────────────┘
```

- Solo se intercepta el **documento HTML principal** de `ffta2.dev`. JS, CSS, imágenes, el WebSocket `wss://server.ffta2.dev` y el flujo OAuth de Discord fluyen **normales** por el WebView sobre el origen real → login y multiplayer intactos.
- El parche JS vive en **tu PC** (`patch-server/patch.js`). Lo editas, refrescas la app en el móvil, y ves el cambio. Cero recompilaciones.

---

## Requisitos (una sola vez)

1. **Node.js** en tu PC (ya lo tienes).
2. **Android Studio** (gratis, ~1 GB) — solo para compilar el APK. Descarga: <https://developer.android.com/studio>
   - Al instalarlo, marca "Android SDK" y "Android SDK Platform" (Te recomiendo SDK Platform 34).
   - No hace falta crear un proyecto; vas a **abrir** el que ya está acá.

---

## Puesta en marcha

### Camino rápido (recomendado) — APK precompilado

Te dejo el APK ya compilado en `ffta2-debug.apk` (firmado en modo debug, 802 KB). No hace falta Android Studio.

1. **Levanta el patch-server en tu PC:**
   ```bash
   cd ffta2-android-wrapper/patch-server
   node server.js
   ```
   Anota la URL que imprime, p. ej. `http://192.168.1.50:8787/patch.js`.
2. **Instala el APK en el móvil:** pasa `ffta2-debug.apk` al teléfono (USB, Drive, descarga directa…) y ábrelo. Activa "Permitir instalar apps de origen desconocido" si te lo pide.
3. **Al primer arranque**, la app te muestra un diálogo pidiendo la **URL del patch-server**. Pon la del paso 1 y pulsa **Guardar**. (Si la equivocas, **pulsación larga** sobre la web vuelve a mostrar el diálogo.)
4. La app carga `https://ffta2.dev` con el parche inyectado → ves el landing real, no "Play on a PC". Loguéate con Discord y juega.

> Para iterar el parche: edita `patch-server/patch.js` en tu PC, guarda, y en el móvil cierra y reabre la app (o recarga). Cero recompilaciones.

### Camino personalizable — proyecto fuente en Android Studio

Si quieres tocar el código Kotlin, cambiar el UA, el target, o regenerar el APK tras editar algo nativo:

### Paso 1 — Levanta el patch-server en tu PC

```bash
cd ffta2-android-wrapper/patch-server
node server.js
```

Verás algo como:

```
patch-server listo.
Patch URL:  http://192.168.1.50:8787/patch.js
...
```

**Anota esa URL** (es la IP de tu PC en tu Wi-Fi). Déjalo corriendo.

> Comprueba desde el móvil que la IP responde: abre esa URL en el navegador del teléfono, debes ver el contenido de `patch.js`.

### Paso 2 — Pon esa URL en la app

Edita `android-app/app/src/main/java/com/ffta2/wrapper/MainActivity.kt`, línea del `PATCH_URL`:

```kotlin
private const val PATCH_URL = "http://192.168.1.50:8787/patch.js"
```

cambiando la IP por la que te dio el patch-server.

### Paso 3 — Abre y compila en Android Studio

1. Android Studio → **File → Open** → selecciona la carpeta `android-app/`.
2. Espera a que sincronice Gradle (la primera vez baja ~500 MB de SDK/Gradle; ten paciencia).
3. Conecta tu móvil por **USB** con **Depuración USB** activada (Ajustes → Opciones de desarrollador → Depuración USB). Acepta el diálogo "¿Permitir depuración?" en el teléfono.
4. Selecciona tu móvil en el dropdown de arriba y pulsa **▶ Run**.
5. La app "ffta2" se abre en el teléfono y carga ffta2.dev con el parche → ves el landing real, no "Play on a PC".

> ¿No quieres USB? En **Build → Build Bundle(s)/APK(s) → Build APK(s)** generas un APK en `app/build/outputs/apk/debug/app-debug.apk`. Lo pasas al móvil y lo instalas (activa "Orígenes desconocidos").

### Paso 4 — Logueate con Discord y juega

Pulsa **Continue with Discord**. El WebView abre el OAuth de Discord, vuelve a `ffta2.dev/auth/discord/callback`, el servidor de ffta2.dev valida tu sesión, y quedas logueado. El WebSocket del multiplayer conecta directo a `wss://server.ffta2.dev`. Todo como en PC.

---

## Iterar el parche (lo bueno)

Edita `patch-server/patch.js` en tu PC. Guarda. En el móvil: **cierra la app y vuelve a abrirla** (o, dentro de ffta2, menú del navegador → recargar). La app pide `patch.js` fresco en cada carga de página → ves el cambio al instante.

Parámetros útiles en `patch.js`:

```js
const DESKTOP_WIDTH = 1280;  // baja a 1024 si se ve muy chico; sube a 1440 para más escritorio
```

### Depuración avanzada (ver consola del juego desde tu PC)

La app tiene `WebView.setWebContentsDebuggingEnabled(true)`. Conecta el móvil por USB y en Chrome de tu PC abre:

```
chrome://inspect/#devices
```

Verás el WebView de ffta2 → **inspect**. Tienes consola, DOM, red, todo. El banner azul `[ffta2-wrapper] patch cargado` confirma que el parche corrió.

---

## Cómo funciona el bypass (lo que pediste investigar)

ffta2.dev bloquea el móvil con UNA condición client-side:

```js
if (matchMedia('(pointer: coarse)').matches &&
    matchMedia('(max-width: 63.98rem) and (pointer: coarse)').matches) {
    mostrar "Play on a PC";   // y el juego no carga
}
```

El parche sobreescribe `window.matchMedia` para que cualquier query con `pointer: coarse` devuelva `matches:false` y cualquier `pointer: fine` devuelva `true`. Además fuerza `width=1280` en el viewport meta para que el CSS del juego se renderice como en un monitor y el navegador lo encoja para caber en el móvil en vertical. No toca `userAgent`, no toca el servidor, no rompe OAuth ni el WS.

Detalle completo de la ingeniería inversa en la conversación previa.

---

## Problemas comunes

| Síntoma | Causa / fix |
|---|---|
| La app abre pero ffta2.dev se ve "en blanco" / sin parchear | El móvil no llega al patch-server. Confirma que PC y móvil están en la **misma red Wi-Fi** y que la IP de `PATCH_URL` es correcta. Cortafuegos del PC: permite conexiones entrantes al puerto 8787. |
| Sigue apareciendo "Play on a PC" | El parche no se inyectó a tiempo. Abre `chrome://inspect` y busca el banner `[ffta2-wrapper] patch cargado` en la consola. Si no está, revisa que `PATCH_URL` responde (`curl http://IP:8787/patch.js`). |
| Discord: "Invalid redirect_uri" | **No debería pasar** (la app carga el origen real ffta2.dev). Si pasa, es que algo interceptó el flujo OAuth — revisa que `shouldInterceptRequest` solo toca el main frame de ffta2.dev (ya lo hace). |
| Las cookies de sesión no persisten entre arranques | Asegúrate de que `CookieManager.setAcceptCookie(true)` (ya está). En Android 11+, las cookies sobreviven reinstalaciones de la app. |
| `cleartext Traffic not permitted` | Ya está `android:usesCleartextTraffic="true"` en el Manifest. Si tu red bloquea HTTP plano, monta el patch-server con HTTPS (certificado auto-firmado) y ajusta la config de seguridad de Android. |
| El texto en vertical es muy chico | En `patch.js` baja `DESKTOP_WIDTH` a `1024`. O pellizca para ampliar (`maximum-scale=4`). |
| No tengo Android Studio | Usa el `ffta2-debug.apk` ya compilado (camino rápido). Solo necesitas instalarlo en el móvil. |

---

## Estructura del proyecto

```
ffta2-android-wrapper/
├── README.md                   ← este archivo
├── ffta2-debug.apk             ← APK precompilado (camino rápido)
├── patch-server/               ← corre en tu PC
│   ├── server.js               ← sirve /patch.js + status page en :8787
│   ├── patch.js                ← EL PARCHE (editable, lo que iteras)
│   └── package.json
└── android-app/                ← abres esto en Android Studio
    ├── settings.gradle
    ├── build.gradle
    ├── gradle.properties
    ├── gradlew / gradlew.bat
    ├── gradle/wrapper/
    │   ├── gradle-wrapper.jar
    │   └── gradle-wrapper.properties
    └── app/
        ├── build.gradle
        └── src/main/
            ├── AndroidManifest.xml
            ├── java/com/ffta2/wrapper/
            │   ├── MainActivity.kt          ← aquí pones PATCH_URL
            │   └── PatchWebViewClient.kt    ← inyección del parche
            └── res/values/strings.xml
```

---

## Notas legales / de juego

- Necesitas tu **ROM `.nds`** de Final Fantasy Tactics A2 (US/EU) para desbloquear el contenido del juego, igual que en PC. La app no lo incluye ni lo facilita.
- Esto es un wrapper de navegador para acceder a ffta2.dev desde un dispositivo que el juego no soporta oficialmente. No modifica el juego ni da ventajas; solo cambia cómo tu dispositivo se presenta al CSS del cliente.
```
