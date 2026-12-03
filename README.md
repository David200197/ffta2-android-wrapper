# ffta2-android-wrapper

App Android mínima (un WebView) que carga `https://ffta2.dev` real e inyecta, **antes de que cargue el bundle del juego**, un parche que derriba la pantalla *"Play on a PC"* y renderiza el layout de escritorio escalado al móvil.

> Diseñado para: **login con Discord** + multiplayer (todo funciona porque la app está sobre el origen real `ffta2.dev`) + iteración del parche **sin servidor ni Node.js**: editas `android-app/app/src/main/assets/patch.js`, compilas con `dev.bat run`, y el cambio viaja dentro del APK.

---

## Arquitectura (en 30 segundos)

```
┌──────────────────────────────────────────────────────────┐
│  App Android (WebView)                                   │
│                                                          │
│  1. El WebView pide https://ffta2.dev/                   │
│  2. PatchWebViewClient intercepta SOLO el HTML principal │
│     (shouldInterceptRequest + isForMainFrame)            │
│  3. Le inyecta <script>assets/patch.js</script>          │
│     justo después de <head>                              │
│  4. Devuelve el HTML parcheado al WebView                │
│  5. patch.js corre ANTES que el bundle del juego →       │
│     matchMedia parcheado + viewport 1280                 │
│                                                          │
│  Todo lo demás (JS/CSS/WS/OAuth) va directo a ffta2.dev  │
│  por el WebView, sin tocar.                              │
└──────────────────────────────────────────────────────────┘
```

- Solo se intercepta el **documento HTML principal** de `ffta2.dev`. JS, CSS, imágenes, el WebSocket `wss://server.ffta2.dev` y el flujo OAuth de Discord fluyen **normales** por el WebView sobre el origen real → login y multiplayer intactos.
- El parche vive **dentro del APK**, en `assets/patch.js`. Se empaqueta en cada build; no hay red, no hay cache, no hay servidor.
- **Sin Node.js, sin patch-server, sin archivos que descargar en runtime.**

---

## Requisitos (una sola vez)

1. **Android Studio** (gratis, ~1 GB) — solo para compilar el APK. Descarga: <https://developer.android.com/studio>
   - Al instalarlo, marca "Android SDK" y "Android SDK Platform" (te recomiendo SDK Platform 34).
   - No hace falta crear un proyecto; vas a **abrir** el que ya está acá.
2. **JDK 17** — Android Studio lo trae incluido (`C:\Program Files\Android\Android Studio\jbr`). Si no, `winget install Microsoft.OpenJDK.17`.
3. **adb (platform-tools)** — suele venir con Android Studio. Si no, `winget install Google.PlatformTools`.
4. **Opcional**: `dev.bat` (script de conveniencia incluido) para compilar/instalar/abrir con un solo comando.

> **Node.js ya no es necesario.** Puedes desinstalarlo (`winget uninstall OpenJS.NodeJS.LTS`) y borrar la carpeta `patch-server/` si aún la tienes.

---

## Puesta en marcha

### Camino rápido con `dev.bat` (recomendado)

1. Conecta el móvil por **USB** con **Depuración USB** activada (Ajustes → Opciones de desarrollador → Depuración USB). Acepta el diálogo "¿Permitir depuración?" en el teléfono.
2. Desde la raíz del proyecto:
   ```bat
   dev.bat doctor      :: opcional: verifica Java, SDK, adb y dispositivo
   dev.bat run         :: compila + instala + abre la app
   ```
3. La app carga `https://ffta2.dev` con el parche inyectado → ves el landing real, no "Play on a PC". Loguéate con Discord y juega.

> ¿Sin USB? Con la misma Wi-Fi, usa `dev.bat pair` (una vez, con el código de "Depuración inalámbrica") y luego `dev.bat connect IP:PUERTO`.

### Camino manual (Android Studio)

1. Android Studio → **File → Open** → selecciona la carpeta `android-app/`.
2. Espera a que sincronice Gradle (la primera vez baja ~500 MB de SDK/Gradle).
3. Conecta el móvil por USB con Depuración USB activa y acepta el diálogo.
4. Selecciona tu móvil en el dropdown de arriba y pulsa **▶ Run**.
5. La app se abre y carga `ffta2.dev` con el parche.

> ¿Solo quieres un APK para pasar al teléfono? **Build → Build Bundle(s)/APK(s) → Build APK(s)** genera `app/build/outputs/apk/debug/app-debug.apk` (o `dev.bat apk`, que además lo copia a `apk/ffta2-debug.apk`). Activa "Orígenes desconocidos" en el móvil e instálalo.

### Logueate con Discord y juega

Pulsa **Continue with Discord**. El WebView abre el OAuth de Discord, vuelve a `ffta2.dev/auth/discord/callback`, el servidor de ffta2.dev valida tu sesión, y quedas logueado. El WebSocket del multiplayer conecta directo a `wss://server.ffta2.dev`. Todo como en PC.

---

## Iterar el parche (sin servidor, sin Node)

Todo el parche vive en **un único archivo**:

```
android-app/app/src/main/assets/patch.js
```

Flujo:

```bat
:: 1. editas android-app\app\src\main\assets\patch.js en tu editor
:: 2. guardas
dev.bat run
:: → gradlew installDebug reempaqueta los assets → APK nuevo → instala → abre
```

Cada `dev.bat run` reconstruye el APK con el `patch.js` actual. `installDebug` reemplaza el APK instalado, así que la app ejecuta el JS nuevo. **No hay cache de por medio** — el parche se sirve siempre desde `assets/` del APK instalado.

Parámetros útiles en `patch.js`:

```js
const DESKTOP_WIDTH = 1280;  // baja a 1024 si se ve muy chico; sube a 1440 para más escritorio
```

Si sospechas que un cambio no llegó (por un build incremental raro), fuerza un rebuild limpio:

```bat
dev.bat clean
dev.bat run
```

### Depuración avanzada (ver consola del juego desde tu PC)

La app llama `WebView.setWebContentsDebuggingEnabled(true)` en builds debug. Conecta el móvil por USB y en Chrome de tu PC abre:

```
chrome://inspect/#devices
```

Verás el WebView de ffta2 → **inspect**. Tienes consola, DOM, red, todo. El banner azul `[ffta2-wrapper] patch cargado` confirma que el parche corrió.

---

## Cómo funciona el bypass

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

## Comandos de `dev.bat`

```
Compilar / instalar
  run              Compila + instala + abre la app en el telefono   (el de todos los días)
  build            Compila el APK debug
  install          Compila + instala (sin abrir)
  release          Compila APK release
  apk              Compila y copia el APK a .\apk\ffta2-debug.apk
  clean            gradlew clean
  uninstall        Desinstala la app del telefono

App en el telefono
  launch           Abre la app
  stop             Cierra la app
  restart          Cierra y vuelve a abrir (recarga la pagina)
  logs             Logcat solo de tu app (Ctrl+C para salir)
  logs-all         Logcat completo con filtro opcional:  dev.bat logs-all chromium
  shot             Captura de pantalla -> .\screenshot.png
  clear            Borra los datos de la app (sesion Discord, storage, etc.)

Dispositivo
  devices          Lista dispositivos adb
  pair             Vincula por Wi-Fi (Depuracion inalambrica -> codigo)
  connect IP:PORT  Conecta por Wi-Fi
  disconnect       Desconecta dispositivos Wi-Fi

Otros
  doctor           Revisa Java, SDK, adb y dispositivo
  help             Esta ayuda
```

---

## Problemas comunes

| Síntoma | Causa / fix |
|---|---|
| La app abre pero ffta2.dev se ve "en blanco" / sin parchear | Revisa `chrome://inspect` y busca el banner `[ffta2-wrapper] patch cargado` en la consola. Si no está, el HTML no se interceptó: comprueba que `PatchWebViewClient.shouldInterceptRequest` recibe `isForMainFrame=true` para `ffta2.dev`. |
| Sigue apareciendo "Play on a PC" | El parche no se inyectó a tiempo. Mismo chequeo que arriba. Si el banner aparece pero la puerta también, edita `patch.js` y confirma que la regex de `pointer: coarse` coincide con lo que consulta el juego. |
| Cambié `assets/patch.js` y no veo el cambio | `dev.bat clean` y `dev.bat run` para forzar rebuild completo. `dev.bat run` por sí solo reempaqueta, pero un build incremental raro podría reusar el APK. |
| Discord: "Invalid redirect_uri" | **No debería pasar** (la app carga el origen real ffta2.dev). Si pasa, es que algo interceptó el flujo OAuth — revisa que `shouldInterceptRequest` solo toca el main frame de ffta2.dev (ya lo hace). |
| Las cookies de sesión no persisten entre arranques | `CookieManager.setAcceptCookie(true)` ya está. En Android 11+, las cookies sobreviven reinstalaciones de la app. |
| `cleartext Traffic not permitted` | No aplica: la app solo habla HTTPS con `ffta2.dev`. `usesCleartextTraffic="true"` está en el Manifest por si acaso, pero ya no hay HTTP plano. |
| El texto en vertical es muy chico | En `patch.js` baja `DESKTOP_WIDTH` a `1024`. O pellizca para ampliar (`maximum-scale=4`). |
| No tengo Android Studio | Compila una vez en cualquier máquina, pasa el `app-debug.apk` al móvil e instálalo. O usa el `dev.bat apk` para generar el APK. |
| `dev.bat` dice "No encuentro un JDK compatible" | Instala JDK 17: `winget install Microsoft.OpenJDK.17`. O abre Android Studio una vez para que se registre su JBR. |
| `dev.bat` dice "No encuentro adb" | `winget install Google.PlatformTools`. O instala Android Studio, que lo incluye. |

---

## Estructura del proyecto

```
ffta2-android-wrapper/
├── README.md                   ← este archivo
├── dev.bat                     ← wrapper de dev.ps1 (doble-click / consola)
├── dev.ps1                     ← CLI: build, install, run, logs, shot…
├── apk/
│   └── ffta2-debug.apk         ← (generado por "dev.bat apk")
└── android-app/                ← ábrelo en Android Studio si prefieres la GUI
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
            ├── assets/
            │   └── patch.js               ← EL PARCHE (editable, único archivo)
            ├── java/com/ffta2/wrapper/
            │   ├── MainActivity.kt        ← WebView + settings
            │   └── PatchWebViewClient.kt  ← intercepta HTML + inyecta patch.js
            └── res/values/strings.xml
```

> `patch-server/` y cualquier dependencia de Node.js han sido eliminados. Si tenías una copia antigua del proyecto, bórrala.

---

## Notas legales / de juego

- Necesitas tu **ROM `.nds`** de Final Fantasy Tactics A2 (US/EU) para desbloquear el contenido del juego, igual que en PC. La app no lo incluye ni lo facilita.
- Esto es un wrapper de navegador para acceder a ffta2.dev desde un dispositivo que el juego no soporta oficialmente. No modifica el juego ni da ventajas; solo cambia cómo tu dispositivo se presenta al CSS del cliente.
```