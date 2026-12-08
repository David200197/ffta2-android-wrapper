<#
 dev.ps1 - CLI todo-en-uno para ffta2-android-wrapper (sin Android Studio abierto)
 Ponlo en la raiz del proyecto (junto a android-app\).
 Uso:  .\dev.ps1 <comando>      o      dev <comando>   (via dev.bat)

 El parche vive en android-app\app\src\main\assets\patch.js y se MINIFICA a
 patch.min.js (el que carga la app) automaticamente antes de cada build/install/run
 (necesita Node.js; ver "minify"). Para iterar: editas patch.js y "run".

 Extra: el sandbox web (web-sandbox\, Playwright) se levanta con ".\dev sandbox".
#>

param(
    [Parameter(Position = 0)][string]$Command = "help",
    [Parameter(Position = 1, ValueFromRemainingArguments = $true)][string[]]$Rest
)

$ErrorActionPreference = "Stop"

$Root      = $PSScriptRoot
$AppDir    = Join-Path $Root "android-app"
$SandboxDir = Join-Path $Root "web-sandbox"
$Package   = "com.ffta2.wrapper"
$Activity  = "$Package/.MainActivity"
$ApkOut    = Join-Path $AppDir "app\build\outputs\apk\debug\app-debug.apk"
$ApkCopy   = Join-Path $Root "apk\ffta2-debug.apk"
$MetricLog = Join-Path $Root "metric.log"
$MetricsJs = Join-Path $Root "metrics.js"

# ---------- helpers ----------

function Say($msg, $color = "Cyan") { Write-Host ">> $msg" -ForegroundColor $color }
function Fail($msg) { Write-Host "ERROR: $msg" -ForegroundColor Red; exit 1 }

# Anade una linea JSON a metric.log (crea el archivo si no existe). UTF-8 sin BOM.
function Append-MetricLine([string]$Line) {
    if (-not $Line) { return }
    [System.IO.File]::AppendAllText($MetricLog, $Line + "`n", (New-Object System.Text.UTF8Encoding($false)))
}

# Lee una clave de un .properties (maneja el escapado de Windows: C\:\\Users\\...)
function Get-Prop($file, $key) {
    if (-not (Test-Path $file)) { return $null }
    $line = Get-Content $file | Where-Object { $_ -match "^\s*$([regex]::Escape($key))\s*=" } | Select-Object -First 1
    if (-not $line) { return $null }
    $v = ($line -replace "^\s*$([regex]::Escape($key))\s*=", "").Trim()
    $v = $v -replace '\\\\', '\' -replace '\\:', ':'
    return $v
}

# Devuelve la version mayor de Java de un JAVA_HOME (lee el archivo "release"); 0 si no puede
function Get-JavaMajor($javaHome) {
    $rel = Join-Path $javaHome "release"
    if (-not (Test-Path $rel)) { return 0 }
    $line = Get-Content $rel | Where-Object { $_ -match '^JAVA_VERSION=' } | Select-Object -First 1
    if ($line -match 'JAVA_VERSION="?(\d+)(?:\.(\d+))?') {
        $maj = [int]$Matches[1]
        if ($maj -eq 1 -and $Matches[2]) { return [int]$Matches[2] }
        return $maj
    }
    return 0
}

function Setup-Env {
    # SDK
    $sdk = $env:ANDROID_HOME
    if (-not $sdk) { $sdk = $env:ANDROID_SDK_ROOT }
    if (-not $sdk) { $sdk = Get-Prop (Join-Path $AppDir "local.properties") "sdk.dir" }
    if (-not $sdk) { $sdk = Join-Path $env:LOCALAPPDATA "Android\Sdk" }
    if (-not (Test-Path $sdk)) { Fail "No encuentro el Android SDK. Define ANDROID_HOME o revisa android-app\local.properties" }
    $env:ANDROID_HOME = $sdk
    $env:ANDROID_SDK_ROOT = $sdk

    # Java: Gradle 8.0 necesita JDK 17 (soporta hasta 19). Busca uno compatible y lo fuerza.
    $cands = @()
    $cands += (Get-Prop (Join-Path $AppDir ".gradle\config.properties") "java.home")
    $cands += $env:JAVA_HOME
    $cands += "C:\Program Files\Android\Android Studio\jbr"
    $cands += (Get-ChildItem -Path "C:\Program Files\Microsoft\jdk-17*", "C:\Program Files\Eclipse Adoptium\jdk-17*", "C:\Program Files\Java\jdk-17*", "C:\Program Files\Zulu\zulu-17*", "C:\Program Files\Amazon Corretto\jdk17*" -Directory -ErrorAction SilentlyContinue | ForEach-Object { $_.FullName })
    $cands = $cands | Where-Object { $_ -and (Test-Path (Join-Path $_ "bin\java.exe")) } | Select-Object -Unique

    $chosen = $cands | Where-Object { (Get-JavaMajor $_) -eq 17 } | Select-Object -First 1
    if (-not $chosen) { $chosen = $cands | Where-Object { $m = Get-JavaMajor $_; $m -ge 11 -and $m -le 19 } | Select-Object -First 1 }
    if (-not $chosen) {
        $found = ($cands | ForEach-Object { "$_ (Java $(Get-JavaMajor $_))" }) -join "; "
        Fail "No encontre un JDK compatible (17). Encontrados: [$found]. Instala con: winget install Microsoft.OpenJDK.17"
    }
    $env:JAVA_HOME = $chosen
    $env:Path = "$chosen\bin;$($env:Path)"

    # adb
    $pt = Join-Path $sdk "platform-tools"
    if (Test-Path (Join-Path $pt "adb.exe")) { $env:Path = "$pt;$($env:Path)" }
    if (-not (Get-Command adb -ErrorAction SilentlyContinue)) {
        Fail "No encuentro adb. Instala con: winget install Google.PlatformTools"
    }
}

# Minifica assets\patch.js -> assets\patch.min.js (web-sandbox\minify.js + esbuild).
# Hace "npm install" solo si falta node_modules o esbuild.
function Invoke-Minify {
    if (-not (Get-Command node -ErrorAction SilentlyContinue)) {
        Fail "No encuentro Node.js (necesario para minificar patch.js). Instala con: winget install OpenJS.NodeJS.LTS"
    }
    if (-not (Get-Command npm -ErrorAction SilentlyContinue)) {
        Fail "No encuentro npm (deberia venir con Node.js)."
    }
    if (-not (Test-Path (Join-Path $SandboxDir "minify.js"))) {
        Fail "No existe $SandboxDir\minify.js"
    }
    Push-Location $SandboxDir
    try {
        if (-not (Test-Path (Join-Path $SandboxDir "node_modules\esbuild"))) {
            Say "esbuild no instalado. Corriendo 'npm install' (la primera vez tarda)..." "Yellow"
            & npm install
            if ($LASTEXITCODE -ne 0) { Fail "npm install fallo (codigo $LASTEXITCODE)" }
        }
        Say "Minificando patch.js..."
        & node minify.js
        if ($LASTEXITCODE -ne 0) { Fail "minify fallo (codigo $LASTEXITCODE)" }
    } finally { Pop-Location }
}

function Gradle {
    param([string[]]$GradleArgs)
    $gw = Join-Path $AppDir "gradlew.bat"
    if (-not (Test-Path $gw)) { Fail "No existe $gw" }
    $jar = Join-Path $AppDir "gradle\wrapper\gradle-wrapper.jar"
    if (-not (Test-Path $jar)) {
        Fail "Falta gradle\wrapper\gradle-wrapper.jar. Regeneralo con: cd android-app; gradle wrapper (o copialo de otra maquina)"
    }
    # Cualquier tarea que empaquete/instale el APK (assemble*, install*, bundle*)
    # minifica antes patch.js -> patch.min.js. Punto unico: build, release, install,
    # run y apk pasan todos por aqui.
    if ($GradleArgs | Where-Object { $_ -match '^(assemble|install|bundle)' }) {
        Invoke-Minify
    }
    Push-Location $AppDir
    try {
        & $gw @GradleArgs
        if ($LASTEXITCODE -ne 0) { Fail "Gradle fallo (codigo $LASTEXITCODE)" }
    } finally { Pop-Location }
}

function Require-Device {
    $out = (& adb devices) | Select-Object -Skip 1 | Where-Object { $_ -match "\S" }
    $ok = $out | Where-Object { $_ -match "\sdevice$" }
    if (-not $ok) {
        $unauth = $out | Where-Object { $_ -match "unauthorized" }
        if ($unauth) { Fail "Telefono sin autorizar: acepta el dialogo de depuracion en la pantalla." }
        Fail "No hay telefono conectado. Usa USB o '.\dev pair' / '.\dev connect IP:PUERTO'."
    }
}

# ---------- comandos ----------

function Cmd-Help {
@"

  dev - ffta2-android-wrapper   (Kotlin + minify de patch.js con Node)

  Compilar / instalar
    run              Compila + instala + abre la app en el telefono   (el de todos los dias)
    build            Compila el APK debug
    install          Compila + instala (sin abrir)
    release          Compila APK release
    apk              Compila y copia el APK a .\apk\ffta2-debug.apk
    clean            gradlew clean
    minify           Minifica patch.js -> patch.min.js (se ejecuta solo antes de
                     run / build / install / release / apk)
    uninstall        Desinstala la app del telefono

  App en el telefono
    launch           Abre la app
    stop             Cierra la app
    restart          Cierra y vuelve a abrir (recarga la pagina)
    logs             Logcat solo de tu app (Ctrl+C para salir)
    logs-all         Logcat completo con filtro opcional:  .\dev logs-all chromium
    inspect          Abre chrome://inspect/#devices (Chrome/Edge) para depurar el WebView
    shot             Captura de pantalla -> .\screenshot\screenshot-YYYYMMDD-HHMMSS.png
    shot-html        Guarda HTML+CSS+JS del viewport -> .\screenshot\html-YYYYMMDD-HHMMSS\
                     (genera index.html, css/, js/, meta.json Y context.md con todo
                      pegado en un solo markdown; usa Chrome DevTools Protocol via adb;
                      sirve como contexto para la IA)
    clear            Borra los datos de la app (sesion Discord, storage, etc.)

  Metricas de rendimiento (solo dev; NO toca el APK ni patch.js)
    metrics          Graba FPS/jank/heap/canvas/PSS/CPU/temp a .\metric.log mientras
                     juegas. Ctrl+C para parar. Opcional: segundos de sondeo (2-30):
                       .\dev metrics 2
                     v2 (atribucion): texturas/framebuffers WebGL vivos, MB subidos
                     a la GPU, listeners por objetivo y CPU main/renderer real.
                     Experimento de viewport (solo vive esta sesion; recarga la
                     pagina al arrancar):
                       .\dev metrics --vw 1280
                     metrics.js se inyecta por CDP solo durante el comando; requiere
                     build debug con el movil conectado y la app en pantalla.
    metrics-mark     Anota un evento con hora en metric.log (desde OTRA consola
                     mientras corre "metrics"):
                       .\dev metrics-mark inicio combate
    metrics-view     Resumen + hallazgos automaticos de la ultima sesion grabada
                     (todas las sesiones:  .\dev metrics-view all )

  Dispositivo
    devices          Lista dispositivos adb
    pair             Vincula por Wi-Fi (Depuracion inalambrica -> codigo)
    connect IP:PORT  Conecta por Wi-Fi
    disconnect       Desconecta dispositivos Wi-Fi

  Sandbox web (Playwright, web-sandbox\)
    sandbox          Levanta el sandbox (npm start; hace npm install si falta)
                     Acepta args para sandbox.js:  .\dev sandbox --shot

  Otros
    doctor           Revisa Java, SDK, adb y dispositivo
    help             Esta ayuda

  Iterar el parche:
    edita  android-app\app\src\main\assets\patch.js  y ejecuta  .\dev run  (minifica solo)

"@ | Write-Host
}

function Cmd-Doctor {
    Setup-Env
    Say "ANDROID_HOME = $env:ANDROID_HOME" "Green"
    Say "JAVA_HOME    = $env:JAVA_HOME" "Green"
    & java -version 2>&1 | ForEach-Object { Write-Host "   $_" }
    & adb version | Select-Object -First 1 | ForEach-Object { Write-Host "   $_" }
    Say "Dispositivos:"
    & adb devices
}

function Cmd-Build   { Setup-Env; Say "Compilando (assembleDebug)...";  Gradle @("assembleDebug");  Say "APK: $ApkOut" "Green" }
function Cmd-Release { Setup-Env; Say "Compilando (assembleRelease)..."; Gradle @("assembleRelease"); Say "Listo (revisa app\build\outputs\apk\release\)" "Green" }
function Cmd-Clean   { Setup-Env; Gradle @("clean") }

function Cmd-Install {
    Setup-Env; Require-Device
    Say "Compilando e instalando (installDebug)..."
    Gradle @("installDebug")
    Say "Instalada." "Green"
}

function Cmd-Launch {
    Setup-Env; Require-Device
    & adb shell am start -n $Activity | Out-Null
    Say "App abierta." "Green"
}

function Cmd-Stop {
    Setup-Env; Require-Device
    & adb shell am force-stop $Package
    Say "App cerrada." "Green"
}

function Cmd-Restart { Cmd-Stop; Start-Sleep -Milliseconds 400; Cmd-Launch }

function Cmd-Run { Cmd-Install; Cmd-Launch }

function Cmd-Apk {
    Setup-Env
    Gradle @("assembleDebug")
    New-Item -ItemType Directory -Force -Path (Split-Path $ApkCopy) | Out-Null
    Copy-Item $ApkOut $ApkCopy -Force
    Say "APK copiado a $ApkCopy" "Green"
}

function Cmd-Uninstall {
    Setup-Env; Require-Device
    & adb uninstall $Package
}

function Cmd-Clear {
    Setup-Env; Require-Device
    & adb shell pm clear $Package
}

function Cmd-Logs {
    Setup-Env; Require-Device
    $procId = ""
    for ($i = 0; $i -lt 10 -and -not $procId; $i++) {
        $procId = ((& adb shell pidof $Package) | Out-String).Trim()
        if (-not $procId) {
            if ($i -eq 0) { Say "La app no esta corriendo, la abro..." "Yellow"; & adb shell am start -n $Activity | Out-Null }
            Start-Sleep -Milliseconds 700
        }
    }
    if (-not $procId) { Fail "No pude obtener el PID de la app." }
    $procId = ($procId -split "\s+")[0]
    Say "Logcat de $Package (pid $procId). Ctrl+C para salir." "Green"
    & adb logcat -v time --pid=$procId
}

function Cmd-LogsAll {
    Setup-Env; Require-Device
    if ($Rest -and $Rest.Count -gt 0) { & adb logcat -v time | Select-String -Pattern ($Rest -join " ") }
    else { & adb logcat -v time }
}

function Cmd-Shot {
    Setup-Env; Require-Device
    $dir  = Join-Path $Root "screenshot"
    New-Item -ItemType Directory -Force -Path $dir | Out-Null
    $name = "screenshot-" + (Get-Date -Format "yyyyMMdd-HHmmss") + ".png"
    $out  = Join-Path $dir $name
    cmd /c "adb exec-out screencap -p > `"$out`""
    if (-not (Test-Path $out) -or (Get-Item $out).Length -eq 0) {
        Fail "No se pudo guardar la captura (¿esta desbloqueado el telefono?)"
    }
    Say "Guardada en $out" "Green"
}

<#
 inspect
 -------
 Abre chrome://inspect/#devices en un navegador Chromium (Chrome o Edge).
 Esa URL es lo que usa DevTools para descubrir el WebView del telefono via adb.
 No requiere que el telefono este conectado para abrir la pagina, pero si
 para que aparezca el target del WebView (por eso llamamos a Setup-Env, que
 deja adb en el PATH de este proceso, y Chrome lo hereda al lanzarse).
#>
function Cmd-Inspect {
    Setup-Env
    $url = "chrome://inspect/#devices"
    $esc = [char]27
    $st  = "$esc\"   # ST (String Terminator) para OSC 8
    Say "Abre este enlace en Chrome o Edge (Ctrl+Click si no es clickable directo):"
    # Hipervinculo OSC 8: ESC ] 8 ; ; URL ST TEXTO ESC ] 8 ; ; ST
    Write-Host "  $esc]8;;$url$st$url$esc]8;;$st"
    Say "Recuerda: chrome:// solo funciona en navegadores Chromium (Chrome/Edge/Brave/etc.)." "DarkGray"
}

<#
 shot-html-desktop
 -----------------
 Version desktop de shot-html: usa Playwright (web-sandbox\shot-html-desktop.js)
 en vez de CDP-por-adb. Carga ffta2.dev con patch.js inyectado y vuelca
 HTML/CSS/JS a .\screenshot\html-desktop-YYYYMMDD-HHMMSS\.
 Acepta flags de shot-html.js:  .\dev shot-html-desktop --headed
#>
function Cmd-ShotHtmlDesktop {
    if (-not (Get-Command node -ErrorAction SilentlyContinue)) {
        Fail "No encuentro Node.js. Instala con: winget install OpenJS.NodeJS.LTS"
    }
    $script = Join-Path $SandboxDir "shot-html-desktop.js"
    if (-not (Test-Path $script)) { Fail "No existe $script" }
    Push-Location $SandboxDir
    try {
        if ($Rest -and $Rest.Count -gt 0) { & node shot-html-desktop.js @Rest }
        else                              { & node shot-html-desktop.js }
        if ($LASTEXITCODE -ne 0) { Fail "shot-html-desktop.js fallo (codigo $LASTEXITCODE)" }
    } finally { Pop-Location }
}

<#
 shot-html
 ---------
 En vez de una foto PNG, captura TODO el contexto del viewport actual del WebView:
   - index.html      = document.documentElement.outerHTML (DOM vivo, post-JS)
   - css/*.css       = cada <link rel=stylesheet> y cada <style> inline
   - js/*.js         = cada <script src> (via fetch) y cada <script> inline
   - meta.json       = URL, titulo, timestamp, PID, conteos

 Como: el WebView tiene debugging activo en builds debug
 (WebView.setWebContentsDebuggingEnabled(true) en MainActivity). Eso expone
 un socket Unix "webview_devtools_remote_<pid>" que habla Chrome DevTools
 Protocol (CDP). Hacemos `adb forward` a un puerto local, pedimos la lista
 de paginas via HTTP (/json), conectamos al WebSocket y usamos
 Runtime.evaluate para correr JS que extrae HTML/CSS/JS del propio contexto
 de la pagina (mismo origen -> fetch funciona para todo lo de ffta2.dev).

 Sirve para pegarle a un LLM: "toma este contexto, dime que cambiar en patch.js".
#>
function Cmd-ShotHtml {
    Setup-Env; Require-Device

    # --- 1. La app debe estar corriendo ---
    $procId = ((& adb shell pidof $Package) | Out-String).Trim()
    if (-not $procId) {
        Fail "La app no esta corriendo. Ejecuta .\dev run primero."
    }
    $procId = ($procId -split "\s+")[0]

    # --- 2. Carpeta de salida ---
    $stamp  = Get-Date -Format "yyyyMMdd-HHmmss"
    $dir    = Join-Path $Root "screenshot\html-$stamp"
    $cssDir = Join-Path $dir "css"
    $jsDir  = Join-Path $dir "js"
    New-Item -ItemType Directory -Force -Path $dir, $cssDir, $jsDir | Out-Null
    $utf8 = New-Object System.Text.UTF8Encoding($false)

    # --- 3. Encontrar el socket de debugging del WebView ---
    Say "Buscando socket de depuracion del WebView (pid $procId)..."
    $unixOut  = (& adb shell cat /proc/net/unix) -join "`n"
    $socketName = $null
    $candidate  = "webview_devtools_remote_$procId"
    if ($unixOut -match [regex]::Escape($candidate)) {
        $socketName = $candidate
    } elseif ($unixOut -match "(webview_devtools_remote\S+)") {
        $socketName = $Matches[1]
    }
    if (-not $socketName) {
        Fail "No encontre socket webview_devtools_remote. Necesitas un build debug (WebView debugging activo). Ejecuta .\dev run."
    }
    Say "Socket: $socketName" "Green"

    # --- 4. Forward a un puerto local libre ---
    $tcpListener = [System.Net.Sockets.TcpListener]::new([System.Net.IPAddress]::Loopback, 0)
    $tcpListener.Start()
    $localPort = ($tcpListener.LocalEndpoint).Port
    $tcpListener.Stop()
    & adb forward tcp:$localPort localabstract:$socketName | Out-Null
    Say "Forward: localhost:$localPort -> $socketName"

    # --- 5. Variables para CDP (accedidas por las funciones internas) ---
    $ws  = $null
    $cts = New-Object System.Threading.CancellationTokenSource
    $script:cdpId = 0

    # --- Funciones internas CDP (ven $ws y $cts por scoping de PowerShell) ---
    function SendCdp([string]$method, $params) {
        $script:cdpId++
        $msg = @{ id = $script:cdpId; method = $method; params = $params } | ConvertTo-Json -Depth 20 -Compress
        $bytes = [System.Text.Encoding]::UTF8.GetBytes($msg)
        $seg   = [ArraySegment[byte]]::new($bytes)
        $ws.SendAsync($seg, [System.Net.WebSockets.WebSocketMessageType]::Text, $true, $cts.Token).Wait()
        return $script:cdpId
    }

    function RecvMsg {
        $ms  = New-Object System.IO.MemoryStream
        $buf = New-Object byte[] 65536
        $seg = [ArraySegment[byte]]::new($buf)
        do {
            $r = $ws.ReceiveAsync($seg, $cts.Token).Result
            $ms.Write($buf, 0, $r.Count)
        } while (-not $r.EndOfMessage)
        $ms.Position = 0
        $sr = New-Object System.IO.StreamReader($ms, [System.Text.Encoding]::UTF8)
        return ($sr.ReadToEnd() | ConvertFrom-Json)
    }

    function SendRecv([string]$method, $params) {
        $id = SendCdp $method $params
        while ($true) {
            $resp = RecvMsg
            # Los eventos de CDP no traen id; los saltamos hasta que llegue
            # la respuesta con el id que esperamos.
            if ($resp.id -and $resp.id -eq $id) { return $resp }
        }
    }

    try {
        # --- 6. Lista de paginas via HTTP ---
        Say "Obteniendo lista de paginas..."
        $pagesJson = (Invoke-WebRequest "http://localhost:$localPort/json" -UseBasicParsing -TimeoutSec 10).Content
        $pages = $pagesJson | ConvertFrom-Json
        $page = $pages | Where-Object { $_.type -eq "page" } | Select-Object -First 1
        if (-not $page) { Fail "No hay paginas en el WebView. ¿Carga ffta2.dev?" }
        Say "Pagina: $($page.url)" "Green"

        $wsUrl = $page.webSocketDebuggerUrl
        if (-not $wsUrl) { Fail "La pagina no expone webSocketDebuggerUrl." }

        # --- 7. Conectar WebSocket ---
        Say "Conectando al WebSocket..."
        $ws = New-Object System.Net.WebSockets.ClientWebSocket
        $ws.ConnectAsync([Uri]$wsUrl, $cts.Token).Wait()
        Say "Conectado." "Green"

        # --- 8. Habilitar Runtime ---
        SendRecv "Runtime.enable" @{} | Out-Null

        # --- 9. Capturar HTML (DOM vivo) ---
        Say "Capturando HTML..."
        $resp = SendRecv "Runtime.evaluate" @{
            expression     = "document.documentElement.outerHTML"
            returnByValue  = $true
        }
        if ($resp.result.exceptionDetails) {
            Fail "Error al obtener HTML: $($resp.result.exceptionDetails.text)"
        }
        $outerHtml = $resp.result.result.value
        $htmlPath  = Join-Path $dir "index.html"
        [System.IO.File]::WriteAllText($htmlPath, $outerHtml, $utf8)
        Say "  HTML: $($outerHtml.Length) chars -> index.html" "Green"

        # --- 10. Capturar CSS (inline + externo via fetch) ---
        Say "Capturando CSS..."
        $cssJs = @'
(async function() {
  var sheets = Array.from(document.styleSheets);
  var result = [];
  for (var i = 0; i < sheets.length; i++) {
    var s = sheets[i];
    if (s.href) {
      try {
        var r = await fetch(s.href, { credentials: "include" });
        var text = await r.text();
        result.push({ index: i, href: s.href, content: text, ok: true });
      } catch(e) {
        var fallback = "";
        try {
          var parts = [];
          for (var j = 0; j < s.cssRules.length; j++) parts.push(s.cssRules[j].cssText);
          fallback = parts.join("\n\n");
        } catch(e2) {}
        result.push({ index: i, href: s.href, content: fallback || ("/* FETCH FAILED: " + e.message + " */"), ok: false });
      }
    } else {
      var inline = "";
      try {
        var parts = [];
        for (var j = 0; j < s.cssRules.length; j++) parts.push(s.cssRules[j].cssText);
        inline = parts.join("\n\n");
      } catch(e) {
        inline = s.ownerNode ? s.ownerNode.textContent : "";
      }
      result.push({ index: i, href: "", content: inline, ok: true });
    }
  }
  return JSON.stringify(result);
})()
'@
        $resp = SendRecv "Runtime.evaluate" @{
            expression     = $cssJs
            awaitPromise   = $true
            returnByValue  = $true
        }
        if ($resp.result.exceptionDetails) {
            Say "  WARN: error extrayendo CSS: $($resp.result.exceptionDetails.text)" "Yellow"
            $cssData = @()
        } else {
            $cssData = $resp.result.result.value | ConvertFrom-Json
        }
        $cssCount = 0
        $usedCssNames = @{}
        $cssFiles = [System.Collections.Generic.List[hashtable]]::new()
        foreach ($sheet in $cssData) {
            if ($sheet.href) {
                try {
                    $u = [Uri]$sheet.href
                    $name = [System.IO.Path]::GetFileName($u.AbsolutePath)
                } catch { $name = "" }
                if (-not $name -or $name -eq "/") { $name = "stylesheet-$($sheet.index).css" }
            } else {
                $name = "inline-$($sheet.index).css"
            }
            # Sanitizar nombre de archivo
            $name = $name -replace '[^\w\.\-]', '_'
            # Dedupe
            if ($usedCssNames.ContainsKey($name)) {
                $usedCssNames[$name]++
                $base = [System.IO.Path]::GetFileNameWithoutExtension($name)
                $name = "${base}-$($usedCssNames[$name]).css"
            } else {
                $usedCssNames[$name] = 0
            }
            $path = Join-Path $cssDir $name
            [System.IO.File]::WriteAllText($path, $sheet.content, $utf8)
            $cssFiles.Add(@{ name=$name; content=$sheet.content; source=$sheet.href; index=$sheet.index })
            $cssCount++
        }
        Say "  CSS: $cssCount archivos -> css/" "Green"

        # --- 11. Capturar JS (inline + externo via fetch) ---
        Say "Capturando JS..."
        $jsJs = @'
(async function() {
  var scripts = Array.from(document.scripts);
  var result = [];
  for (var i = 0; i < scripts.length; i++) {
    var s = scripts[i];
    if (s.src) {
      try {
        var r = await fetch(s.src, { credentials: "include" });
        var text = await r.text();
        result.push({ index: i, src: s.src, content: text, ok: true });
      } catch(e) {
        result.push({ index: i, src: s.src, content: "/* FETCH FAILED: " + e.message + " */", ok: false });
      }
    } else {
      result.push({ index: i, src: "", content: s.textContent || "", ok: true });
    }
  }
  return JSON.stringify(result);
})()
'@
        $resp = SendRecv "Runtime.evaluate" @{
            expression     = $jsJs
            awaitPromise   = $true
            returnByValue  = $true
        }
        if ($resp.result.exceptionDetails) {
            Say "  WARN: error extrayendo JS: $($resp.result.exceptionDetails.text)" "Yellow"
            $jsData = @()
        } else {
            $jsData = $resp.result.result.value | ConvertFrom-Json
        }
        $jsCount = 0
        $usedJsNames = @{}
        $jsFiles = [System.Collections.Generic.List[hashtable]]::new()
        foreach ($script in $jsData) {
            if ($script.src) {
                try {
                    $u = [Uri]$script.src
                    $name = [System.IO.Path]::GetFileName($u.AbsolutePath)
                } catch { $name = "" }
                if (-not $name -or $name -eq "/") { $name = "script-$($script.index).js" }
            } else {
                $name = "inline-$($script.index).js"
            }
            $name = $name -replace '[^\w\.\-]', '_'
            if ($usedJsNames.ContainsKey($name)) {
                $usedJsNames[$name]++
                $base = [System.IO.Path]::GetFileNameWithoutExtension($name)
                $name = "${base}-$($usedJsNames[$name]).js"
            } else {
                $usedJsNames[$name] = 0
            }
            $path = Join-Path $jsDir $name
            [System.IO.File]::WriteAllText($path, $script.content, $utf8)
            $jsFiles.Add(@{ name=$name; content=$script.content; source=$script.src; index=$script.index })
            $jsCount++
        }
        Say "  JS: $jsCount archivos -> js/" "Green"

        # --- 12. Guardar metadata ---
        $meta = [ordered]@{
            url       = $page.url
            title     = $page.title
            timestamp = (Get-Date -Format "yyyy-MM-dd HH:mm:ss")
            package   = $Package
            pid       = $procId
            socket    = $socketName
            htmlFile  = "index.html"
            cssCount  = $cssCount
            jsCount   = $jsCount
        }
        $metaPath = Join-Path $dir "meta.json"
        $meta | ConvertTo-Json -Depth 5 | Out-File -FilePath $metaPath -Encoding utf8

        # --- 13. Generar context.md (todo pegado en un solo markdown) ---
        Say "Generando context.md..."
        $sb = New-Object System.Text.StringBuilder
        [void]$sb.AppendLine('# Contexto capturado - ffta2-android-wrapper')
        [void]$sb.AppendLine('')
        [void]$sb.AppendLine('- **URL:** ' + $page.url)
        [void]$sb.AppendLine('- **Titulo:** ' + $page.title)
        [void]$sb.AppendLine('- **Timestamp:** ' + $meta.timestamp)
        [void]$sb.AppendLine('- **Package:** ' + $Package)
        [void]$sb.AppendLine('- **PID:** ' + $procId)
        [void]$sb.AppendLine('- **Socket:** ' + $socketName)
        [void]$sb.AppendLine('- **HTML:** ' + $outerHtml.Length + ' chars')
        [void]$sb.AppendLine('- **CSS:** ' + $cssCount + ' archivos')
        [void]$sb.AppendLine('- **JS:** ' + $jsCount + ' archivos')
        [void]$sb.AppendLine('')
        [void]$sb.AppendLine('---')
        [void]$sb.AppendLine('')
        [void]$sb.AppendLine('## HTML (index.html)')
        [void]$sb.AppendLine('')
        [void]$sb.AppendLine('```html')
        [void]$sb.AppendLine($outerHtml)
        [void]$sb.AppendLine('```')
        [void]$sb.AppendLine('')
        [void]$sb.AppendLine('---')
        [void]$sb.AppendLine('')
        [void]$sb.AppendLine('## CSS')
        [void]$sb.AppendLine('')
        foreach ($f in $cssFiles) {
            $src = if ($f.source) { $f.source } else { '(inline)' }
            [void]$sb.AppendLine('### css/' + $f.name + '  —  ' + $src)
            [void]$sb.AppendLine('')
            [void]$sb.AppendLine('```css')
            [void]$sb.AppendLine($f.content)
            [void]$sb.AppendLine('```')
            [void]$sb.AppendLine('')
        }
        [void]$sb.AppendLine('---')
        [void]$sb.AppendLine('')
        [void]$sb.AppendLine('## JS')
        [void]$sb.AppendLine('')
        foreach ($f in $jsFiles) {
            $src = if ($f.source) { $f.source } else { '(inline)' }
            [void]$sb.AppendLine('### js/' + $f.name + '  —  ' + $src)
            [void]$sb.AppendLine('')
            [void]$sb.AppendLine('```js')
            [void]$sb.AppendLine($f.content)
            [void]$sb.AppendLine('```')
            [void]$sb.AppendLine('')
        }
        $ctxPath = Join-Path $dir 'context.md'
        [System.IO.File]::WriteAllText($ctxPath, $sb.ToString(), $utf8)
        Say "  context.md generado ($($sb.Length) chars)" "Green"

        # --- 14. Cerrar WebSocket ---
        try {
            $ws.CloseAsync([System.Net.WebSockets.WebSocketCloseStatus]::NormalClosure, "", $cts.Token).Wait() | Out-Null
        } catch {}
    }
    finally {
        # Siempre liberar el forward, incluso si algo falla
        & adb forward --remove tcp:$localPort 2>$null
    }

    Say ""
    Say "Carpeta guardada en: $dir" "Green"
    Say "  index.html  (DOM vivo, $($outerHtml.Length) chars)"
    Say "  css/        ($cssCount archivos)"
    Say "  js/         ($jsCount archivos)"
    Say "  meta.json   (URL, timestamp, etc.)"
    Say "  context.md  (TODO pegado en un solo markdown para LLM)"
    Say ""
    Say "Tip: pega context.md a un LLM como contexto para iterar patch.js" "Cyan"
}

<#
 sandbox
 -------
 Levanta web-sandbox\sandbox.js via npm. Si es la primera vez (no hay
 node_modules\), corre "npm install" automaticamente. Los argumentos
 extra se pasan al script:   .\dev sandbox --shot   ->  npm start -- --shot
                             ->  node sandbox.js --shot
 Necesitas Node.js en PATH (winget install OpenJS.NodeJS.LTS).
#>
function Cmd-Sandbox {
    if (-not (Get-Command node -ErrorAction SilentlyContinue)) {
        Fail "No encuentro Node.js. Instala con: winget install OpenJS.NodeJS.LTS"
    }
    if (-not (Get-Command npm -ErrorAction SilentlyContinue)) {
        Fail "No encuentro npm (deberia venir con Node.js)."
    }
    if (-not (Test-Path (Join-Path $SandboxDir "package.json"))) {
        Fail "No existe $SandboxDir\package.json"
    }

    Push-Location $SandboxDir
    try {
        if (-not (Test-Path (Join-Path $SandboxDir "node_modules"))) {
            Say "node_modules no existe. Corriendo 'npm install' (la primera vez tarda)..." "Yellow"
            & npm install
            if ($LASTEXITCODE -ne 0) { Fail "npm install fallo (codigo $LASTEXITCODE)" }
        }

        if ($Rest -and $Rest.Count -gt 0) {
            Say "Ejecutando: npm start -- $($Rest -join ' ')" "Cyan"
            & npm start -- @Rest
        } else {
            Say "Ejecutando: npm start" "Cyan"
            & npm start
        }
        if ($LASTEXITCODE -ne 0) { Fail "npm start fallo (codigo $LASTEXITCODE)" }
    } finally { Pop-Location }
}

function Cmd-Minify { Invoke-Minify }

function Cmd-Devices { Setup-Env; & adb devices -l }

function Cmd-Pair {
    Setup-Env
    Say "En el telefono: Opciones de desarrollador -> Depuracion inalambrica -> Vincular con codigo." "Yellow"
    $hp = Read-Host "IP:PUERTO de vinculacion (el de la ventana del codigo)"
    & adb pair $hp
    if ($LASTEXITCODE -eq 0) {
        $c = Read-Host "Ahora IP:PUERTO de conexion (el de la pantalla principal de Depuracion inalambrica)"
        & adb connect $c
    }
}

function Cmd-Connect {
    Setup-Env
    if (-not $Rest -or $Rest.Count -eq 0) { Fail "Uso: .\dev connect 192.168.1.50:37123" }
    & adb connect $Rest[0]
}

function Cmd-Disconnect { Setup-Env; & adb disconnect }

# ==============================================================================
#  METRICAS DE RENDIMIENTO (solo dev)
# ==============================================================================
#  Graba en .\metric.log (JSON-lines) todo lo necesario para diagnosticar el
#  "bajon de FPS que empeora con el tiempo" en combate:
#
#   - EN PAGINA (metrics.js v2, inyectado por CDP como shot-html, SOLO mientras
#     corre este comando): FPS, peor segundo, jank (p95/max de separacion entre
#     frames), ms de ejecucion de los callbacks rAF, long tasks, heap JS
#     (performance.memory), GCs, nodos DOM, no+MB de canvas (backing-store),
#     timers y listeners activos (leaks), memoria WebAssembly del emulador,
#     createImageBitmap/AudioBufferSource/AudioContext/WebSocket acumulados,
#     errores JS y perdida de contexto WebGL. v2 anade ATRIBUCION: objetos
#     WebGL vivos por tipo (texturas, framebuffers, buffers, ...), bytes
#     subidos a la GPU (texImage2D/texSubImage2D/texStorage2D) y listeners
#     desglosados por objetivo (window/document/canvas/...) y tipo de evento.
#   - NATIVAS (adb, cada poll): PSS total y Graphics (GPU) via dumpsys
#     meminfo, CPU real de TODOS los procesos del paquete por delta de
#     /proc/<pid>/stat (main vs renderer; dumpsys cpuinfo daba 0% casi
#     siempre en el A16), temperatura de bateria, estado termico, frecuencias
#     actuales de CPU (throttling) y janky% de la UI.
#
#  No modifica el APK, no toca patch.js, y en produccion no existe: el
#  colector vive solo en la pagina mientras el comando esta corriendo.
#
#  Uso:
#    .\dev metrics              (sondeo cada 5s; Ctrl+C para terminar)
#    .\dev metrics 2            (sondeo cada 2s, mas fino)
#    .\dev metrics --vw 1280    (v2, EXPERIMENTO: fuerza ancho CSS 1280px y
#                                recarga la pagina, para medir si la fuga GPU
#                                baja con menos pixeles; solo vive esta sesion)
#    .\dev metrics-mark texto   (anotar "inicio combate", etc., en otra consola)
#    .\dev metrics-view         (resumen + hallazgos al terminar)
# ==============================================================================
function Cmd-Metrics {
    Setup-Env; Require-Device

    # Segundos de sondeo (2..30, default 5) y flag v2 --vw <ancho>
    # (experimento de viewport reducido: lo aplica por CDP y recarga la
    # pagina UNA vez para que el juego arranque ya con ese ancho).
    $pollSec = 5
    $vwWidth = 0
    if ($Rest -and $Rest.Count -gt 0) {
        $filtered = New-Object System.Collections.Generic.List[string]
        for ($i = 0; $i -lt $Rest.Count; $i++) {
            $a = "$($Rest[$i])"
            if ($a -eq "--vw" -and ($i + 1) -lt $Rest.Count) {
                $w = 0
                if ([int]::TryParse("$($Rest[$i + 1])", [ref]$w) -and $w -ge 320 -and $w -le 3840) {
                    $vwWidth = $w
                    $i++
                    continue
                }
            }
            $filtered.Add($a)
        }
        $Rest = @($filtered)
        if ($Rest.Count -gt 0) {
            $n = 0
            if ([int]::TryParse($Rest[0], [ref]$n) -and $n -ge 2 -and $n -le 30) { $pollSec = $n }
        }
    }

    if (-not (Test-Path $MetricsJs)) { Fail "No existe $MetricsJs" }
    $metricsSrc = [System.IO.File]::ReadAllText($MetricsJs)

    # --- 1) la app debe estar corriendo ---
    $procId = ((& adb shell pidof $Package) | Out-String).Trim()
    if (-not $procId) {
        Say "La app no esta corriendo, la abro..." "Yellow"
        & adb shell am start -n $Activity | Out-Null
        $ok = $false
        for ($i = 0; $i -lt 20; $i++) {
            Start-Sleep -Milliseconds 700
            $procId = ((& adb shell pidof $Package) | Out-String).Trim()
            if ($procId) { $ok = $true; break }
        }
        if (-not $ok) { Fail "No pude arrancar la app." }
    }
    $procId = ($procId -split "\s+")[0]
    & adb logcat -c 2>$null

    # Offset de reloj PC vs movil (para correlacionar marcas con muestras)
    $clockOff = 0
    try {
        $devNow = [double](((& adb shell date +%s) | Out-String).Trim())
        if ($devNow -gt 0) { $clockOff = [Math]::Round([DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() - $devNow * 1000) }
    } catch {}

    # Cabecera de sesion
    $model = ""; $rel = ""
    try {
        $model = ((& adb shell getprop ro.product.model) | Out-String).Trim()
        $rel   = ((& adb shell getprop ro.build.version.release) | Out-String).Trim()
    } catch {}
    Append-MetricLine (@{
        type = "session"; t = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
        device = $model; android = $rel; package = $Package; pid = [int]$procId
        pollSec = $pollSec; clockOffsetMs = $clockOff; tool = "dev-metrics v2"
    } | ConvertTo-Json -Compress)

    # --- 2) mini cliente CDP (mismo canal que shot-html) ---
    $script:ws       = $null
    $script:cdpId    = 0
    $script:fwdPort  = 0
    $script:pageUrl  = ""
    $script:lastJsId = 0

    function Cdp-Teardown {
        try {
            if ($script:ws -and $script:ws.State -eq [System.Net.WebSockets.WebSocketState]::Open) {
                $null = $script:ws.CloseAsync([System.Net.WebSockets.WebSocketCloseStatus]::NormalClosure, "", [System.Threading.CancellationToken]::None)
            }
        } catch {}
        $script:ws = $null
        try {
            if ($script:fwdPort -gt 0) { & adb forward --remove tcp:$($script:fwdPort) 2>$null }
        } catch {}
        $script:fwdPort = 0
    }

    function Cdp-Connect {
        # Conecta el WebSocket a la pagina del juego. Devuelve $true si lo logro.
        Cdp-Teardown
        $p = ((& adb shell pidof $Package) | Out-String).Trim()
        if (-not $p) { return $false }
        $p = ($p -split "\s+")[0]
        $unixOut = (& adb shell cat /proc/net/unix) -join "`n"
        $socketName = $null
        $cand = "webview_devtools_remote_$p"
        if ($unixOut -match [regex]::Escape($cand)) { $socketName = $cand }
        elseif ($unixOut -match "(webview_devtools_remote\S+)") { $socketName = $Matches[1] }
        if (-not $socketName) { return $false }

        $tl = [System.Net.Sockets.TcpListener]::new([System.Net.IPAddress]::Loopback, 0)
        $tl.Start(); $port = ($tl.LocalEndpoint).Port; $tl.Stop()
        & adb forward tcp:$port localabstract:$socketName | Out-Null
        $script:fwdPort = $port
        try {
            $pages = (Invoke-WebRequest "http://localhost:$port/json" -UseBasicParsing -TimeoutSec 5).Content | ConvertFrom-Json
            # Preferir SIEMPRE la pagina del juego (el popup OAuth de Discord
            # tambien aparece como page y no queremos medirlo a el).
            $page = $pages | Where-Object { $_.type -eq "page" -and "$($_.url)" -match "ffta2\.dev" } | Select-Object -First 1
            if (-not $page) { $page = $pages | Where-Object { $_.type -eq "page" } | Select-Object -First 1 }
            if (-not $page) { return $false }
            $script:pageUrl = [string]$page.url
            if (-not $page.webSocketDebuggerUrl) { return $false }
            $ws = New-Object System.Net.WebSockets.ClientWebSocket
            $connected = $ws.ConnectAsync([Uri]$page.webSocketDebuggerUrl, [System.Threading.CancellationToken]::None).Wait(8000)
            if (-not $connected -or $ws.State -ne [System.Net.WebSockets.WebSocketState]::Open) { return $false }
            $script:ws = $ws
            $script:cdpId = 0
            $null = Cdp-SendRecv "Runtime.enable" @{}
            $script:vwApplied = $false   # v2: re-aplicar el override en cada reconexion
            return $true
        } catch { return $false }
    }

    function Cdp-Send([string]$method, $params) {
        $script:cdpId++
        $msg = @{ id = $script:cdpId; method = $method; params = $params } | ConvertTo-Json -Depth 20 -Compress
        $bytes = [System.Text.Encoding]::UTF8.GetBytes($msg)
        # Wait(5000): un socket muerto no debe colgar la sesion entera
        $ok = $script:ws.SendAsync([ArraySegment[byte]]::new($bytes), [System.Net.WebSockets.WebSocketMessageType]::Text, $true, [System.Threading.CancellationToken]::None).Wait(5000)
        if (-not $ok) { throw "CDP send timeout (socket muerto?)" }
        return $script:cdpId
    }

    function Cdp-Recv {
        $ms  = New-Object System.IO.MemoryStream
        $buf = New-Object byte[] 65536
        $seg = [ArraySegment[byte]]::new($buf)
        # Receive con limite de tiempo: un renderer muerto puede dejar la
        # operacion colgada para siempre (ni el CancellationToken la desbloquea).
        # Wait(8000) devuelve $false al vencer -> Abort() corta el socket y
        # la sesion se recupera en el siguiente ciclo reconectando por CDP.
        do {
            $task = $script:ws.ReceiveAsync($seg, [System.Threading.CancellationToken]::None)
            if (-not $task.Wait(8000)) {
                try { $script:ws.Abort() } catch {}
                throw "CDP recv timeout (socket muerto)"
            }
            $r = $task.Result
            $ms.Write($buf, 0, $r.Count)
        } while (-not $r.EndOfMessage)
        $ms.Position = 0
        $sr = New-Object System.IO.StreamReader($ms, [System.Text.Encoding]::UTF8)
        return ($sr.ReadToEnd() | ConvertFrom-Json)
    }

    function Cdp-SendRecv([string]$method, $params) {
        $id = Cdp-Send $method $params
        while ($true) {
            $resp = Cdp-Recv
            if ($resp.id -and $resp.id -eq $id) { return $resp }
        }
    }

    function Cdp-Eval([string]$expr) {
        $r = Cdp-SendRecv "Runtime.evaluate" @{ expression = $expr; returnByValue = $true; awaitPromise = $true }
        if ($r.result.exceptionDetails) { throw ("CDP evaluate: " + $r.result.exceptionDetails.text) }
        return $r.result.result.value
    }

    # v2: CPU de TODOS los procesos del paquete leyendo /proc/<pid>/stat.
    # dumpsys cpuinfo devolvio 0% en casi toda la sesion del A16 (el formato
    # de sus lineas varia por build de Android); el delta de utime+stime entre
    # ciclos es exacto y estable. Devuelve @(pid->ticks, pid->nombre, n).
    function Read-AppCpu {
        $ticks = @{}
        $names = @{}
        $n = 0
        try {
            $psOut = & adb shell 'for p in $(ps -A -o PID,NAME 2>/dev/null | grep ffta2 | cut -f1 -d" "); do echo "P $p $(tr "\0" " " < /proc/$p/cmdline 2>/dev/null)"; cat /proc/$p/stat 2>/dev/null; done'
            $curPid = $null
            $curName = ""
            foreach ($l in @($psOut)) {
                $tl = "$l".Trim()
                if (-not $tl) { continue }
                if ($tl.StartsWith("P ")) {
                    $parts = $tl -split "\s+", 3
                    if ($parts.Count -ge 2) {
                        $curPid = $parts[1]
                        $curName = ""
                        if ($parts.Count -ge 3) { $curName = "$($parts[2])".Trim() }
                    }
                    continue
                }
                if ($curPid -and $tl -match '^\d+ \(') {
                    $f = $tl -split "\s+"
                    if ($f.Count -ge 15) {
                        # campos 14/15 (indices 13/14) = utime/stime en ticks (CLK_TCK=100)
                        $ticks[$curPid] = [double]$f[13] + [double]$f[14]
                        $names[$curPid] = $curName
                        $n++
                    }
                    $curPid = $null
                }
            }
        } catch {}
        return @($ticks, $names, $n)
    }

    function Inject-Metrics {
        try {
            $expr = "window.__FFTA2_METRICS_OPTS={startId:$($script:lastJsId)};(" + $metricsSrc + ")(window.__FFTA2_METRICS_OPTS)"
            return Cdp-Eval $expr
        } catch { return $null }
    }

    # Reconstruye una linea JSON con "type" fijo (conserva el resto de campos)
    function ConvertTo-MetricJson($Obj, [string]$TypeName) {
        $o = [ordered]@{}
        $o["type"] = $TypeName
        if ($Obj -is [string]) { $o["raw"] = $Obj }
        else {
            foreach ($p in $Obj.PSObject.Properties) {
                if ($p.Name -ne "type") { $o[$p.Name] = $p.Value }
            }
        }
        return ($o | ConvertTo-Json -Depth 6 -Compress)
    }

    # Escribe una muestra/ev js si su id es nuevo (dedup entre canal CDP y logcat)
    function Save-JsObj($Obj) {
        if ($null -eq $Obj) { return $false }
        try {
            $oid = [int]$Obj.id
            if ($oid -gt $script:lastJsId) {
                $script:lastJsId = $oid
                $tn = "js"
                if ("$($Obj.type)" -eq "ev") { $tn = "ev" }
                Append-MetricLine (ConvertTo-MetricJson $Obj $tn)
                return $true
            }
        } catch {}
        return $false
    }

    Say "Grabando metricas en $MetricLog (sondeo cada ${pollSec}s). Ctrl+C para terminar."
    Say "JUEGA y reproduce el bajon de FPS; la sesion sigue grabando mientras juegas."
    Say "Marca eventos desde OTRA consola:   .\dev metrics-mark inicio combate"
    Say "Pantalla siempre encendida (opc.):   adb shell svc power stayon usb"
    Say "OJO: si minimizas o bloqueas el telefono la app se cierra y la sesion termina." "Yellow"

    $injected   = $false
    $missStreak = 0
    $deadStreak = 0
    $totalJs = 0; $totalEv = 0; $totalNat = 0
    $lastSample = $null
    $lastNat = $null
    $script:vwApplied = $false
    $script:vwReloaded = $false
    # v2: baseline de CPU por /proc para que el PRIMER ciclo ya tenga delta
    $script:cpuPrev = $null
    $script:cpuPrevAt = $null
    try {
        $bc = Read-AppCpu
        if ($bc[2] -gt 0) { $script:cpuPrev = $bc[0]; $script:cpuPrevAt = [DateTime]::UtcNow }
    } catch {}
    $sw = New-Object System.Diagnostics.Stopwatch
    $sw.Start()

    try {
        while ($true) {
            $t0 = $sw.ElapsedMilliseconds

            # --- 1) la app sigue viva? ---
            $pidNow = ((& adb shell pidof $Package) | Out-String).Trim()
            if (-not $pidNow) {
                $deadStreak++
                if ($deadStreak -ge 3) {
                    Say "La app se cerro (minimizada, pantalla bloqueada o crash). Fin de la sesion." "Yellow"
                    break
                }
            } else { $deadStreak = 0 }

            # --- 2) inyectar / drenar por CDP (canal primario) ---
            if ($pidNow) {
                if (-not $injected) {
                    if (-not $script:ws -or $script:ws.State -ne [System.Net.WebSockets.WebSocketState]::Open) {
                        $null = Cdp-Connect
                    }
                    if ($script:ws -and $script:ws.State -eq [System.Net.WebSockets.WebSocketState]::Open -and $script:pageUrl -match "ffta2\.dev") {
                        # v2: override de viewport (--vw). Se aplica por conexion
                        # (Chromium lo borra al desconectar el DevTools) y la
                        # pagina se recarga UNA sola vez para que el juego mida
                        # el nuevo ancho desde el arranque. Al salir (Ctrl+C) o
                        # cerrar el socket, el override desaparece solo.
                        if ($vwWidth -gt 0 -and -not $script:vwApplied) {
                            try {
                                $null = Cdp-SendRecv "Emulation.setDeviceMetricsOverride" @{
                                    width = $vwWidth; height = 0; deviceScaleFactor = 0; mobile = $false }
                                if (-not $script:vwReloaded) {
                                    $null = Cdp-SendRecv "Page.reload" @{}
                                    $script:vwReloaded = $true
                                    Say "Viewport experimental: ancho CSS $vwWidth px + recarga de la pagina." "Yellow"
                                    Say "Si el juego se ve mal, Ctrl+C y todo vuelve a la normalidad." "DarkGray"
                                    Start-Sleep -Milliseconds 3000
                                } else {
                                    Say "Viewport experimental re-aplicado ($vwWidth px)." "DarkGray"
                                }
                            } catch {
                                Say "No pude aplicar el override de viewport: $($_.Exception.Message)" "Yellow"
                            }
                            $script:vwApplied = $true
                        }
                        $envVal = Inject-Metrics
                        if ($envVal) {
                            $injected = $true
                            Append-MetricLine (ConvertTo-MetricJson $envVal "env")
                            Say "metrics.js inyectado en: $($script:pageUrl)" "Green"
                        }
                    }
                }
                if ($injected) {
                    try {
                        $drainVal = Cdp-Eval "(function(){var m=window.__ffta2Metrics;if(!m||!m.running)return 'missing';return JSON.stringify(m.drain())})()"
                        if ("$drainVal" -eq "missing") {
                            $missStreak++
                            if ($missStreak -ge 2) {
                                $injected = $false
                                $script:ws = $null
                                $missStreak = 0
                                Say "La pagina se recargo: re-inyectando metrics.js..." "Yellow"
                            }
                        } elseif ($drainVal) {
                            $missStreak = 0
                            $arr = $null
                            try { $arr = $drainVal | ConvertFrom-Json } catch {}
                            if ($arr) {
                                foreach ($s in @($arr)) {
                                    if (Save-JsObj $s) {
                                        if ("$($s.type)" -eq "ev") { $totalEv++ }
                                        else { $lastSample = $s; $totalJs++ }
                                    }
                                }
                            }
                        } else { $missStreak = 0 }
                    } catch {
                        # WebSocket roto (renderer muerto / pagina recargada):
                        # reconectar en la proxima vuelta
                        $script:ws = $null
                        $injected = $false
                    }
                }
            }

            # --- 3) canal de respaldo: consola de la pagina via logcat ---
            try {
                $lc = & adb logcat -d -v epoch -s chromium:I
                foreach ($ln in @($lc)) {
                    if (-not $ln) { continue }
                    $sln = "$ln"
                    if ($sln.IndexOf("ffta2-metrics") -lt 0) { continue }
                    # formato: <epoch> I/chromium( pid): [INFO:CONSOLE(n)] "<msg>", source: ...
                    $i = $sln.IndexOf("] ")
                    if ($i -lt 0) { continue }
                    $rest = $sln.Substring($i + 2).Trim()
                    if (-not $rest.StartsWith('"')) { continue }
                    $si = $rest.LastIndexOf('", source:')
                    if ($si -ge 0) { $rest = $rest.Substring(0, $si + 1) }
                    if ($rest.Length -lt 2) { continue }
                    $inner = $rest.Substring(1, $rest.Length - 2)
                    $payload = $null
                    try { $payload = ('"' + $inner + '"') | ConvertFrom-Json } catch {}
                    if (-not $payload) { continue }
                    $payload = "$payload"
                    if (-not $payload.StartsWith("[ffta2-metrics]")) { continue }
                    $obj = $null
                    try { $obj = $payload.Substring(15) | ConvertFrom-Json } catch {}
                    if ($obj) {
                        if (Save-JsObj $obj) {
                            if ("$($obj.type)" -eq "ev") { $totalEv++ }
                            else { $lastSample = $obj; $totalJs++ }
                        }
                    }
                }
            } catch {}

            # --- 4) sondas nativas (memoria, cpu, temperatura, frecuencias) ---
            $nat = [ordered]@{ type = "native"; t = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() }
            if ($pidNow) {
                try {
                    $mem = (& adb shell dumpsys meminfo $Package) -join "`n"
                    $pss = 0; $gfx = 0; $jav = 0; $nheap = 0
                    foreach ($m in [regex]::Matches($mem, "TOTAL PSS:\s+(\d+)")) { $pss += [double]$m.Groups[1].Value }
                    if ($pss -eq 0) {
                        foreach ($m in [regex]::Matches($mem, "(?m)^\s*TOTAL\s+(\d+)")) { $pss += [double]$m.Groups[1].Value }
                    }
                    foreach ($m in [regex]::Matches($mem, "Graphics:\s+(\d+)"))  { $gfx   += [double]$m.Groups[1].Value }
                    foreach ($m in [regex]::Matches($mem, "Java Heap:\s+(\d+)")) { $jav   += [double]$m.Groups[1].Value }
                    foreach ($m in [regex]::Matches($mem, "Native Heap:\s+(\d+)")) { $nheap += [double]$m.Groups[1].Value }
                    $nat["pss"]   = [math]::Round($pss / 1024, 1)
                    $nat["gfx"]   = [math]::Round($gfx / 1024, 1)
                    $nat["jav"]   = [math]::Round($jav / 1024, 1)
                    $nat["nheap"] = [math]::Round($nheap / 1024, 1)
                } catch {}
                try {
                    # v2: CPU por delta de /proc (dumpsys cpuinfo dio 0% casi
                    # toda la sesion del A16). % relativo a UN nucleo: la suma
                    # de main+renderer puede superar 100 en un movil 8-core.
                    $cc = Read-AppCpu
                    $tNow = $cc[0]; $nNow = $cc[1]
                    if ($cc[2] -gt 0) {
                        if ($script:cpuPrev -and $script:cpuPrevAt) {
                            $elapsed = ([DateTime]::UtcNow - $script:cpuPrevAt).TotalSeconds
                            if ($elapsed -gt 0.5) {
                                $cpuTot = 0.0; $cpuMain = 0.0; $cpuRend = 0.0
                                foreach ($cp in $tNow.Keys) {
                                    $pv = $script:cpuPrev[$cp]
                                    if ($null -ne $pv) {
                                        $pct = ([double]$tNow[$cp] - [double]$pv) / $elapsed
                                        if ($pct -lt 0) { $pct = 0 }
                                        $cpuTot += $pct
                                        if ("$($nNow[$cp])" -match ':sandboxed|:privileged') { $cpuRend += $pct }
                                        else { $cpuMain += $pct }
                                    }
                                }
                                $nat["cpu"]  = [math]::Round($cpuTot, 1)
                                $nat["cpuM"] = [math]::Round($cpuMain, 1)
                                $nat["cpuR"] = [math]::Round($cpuRend, 1)
                                $nat["cpuN"] = $cc[2]
                            }
                        }
                        $script:cpuPrev = $tNow
                        $script:cpuPrevAt = [DateTime]::UtcNow
                    }
                } catch {}
                try {
                    $bat = (& adb shell dumpsys battery) -join "`n"
                    $m2 = [regex]::Match($bat, "temperature:\s+(\d+)")
                    if ($m2.Success) { $nat["temp"] = [math]::Round([double]$m2.Groups[1].Value / 10.0, 1) }
                } catch {}
                try {
                    $th = (& adb shell dumpsys thermalservice) -join "`n"
                    $m3 = [regex]::Match($th, "(?i)thermal\s*status[:\s=]+(none|light|moderate|severe|critical|emergency)")
                    if ($m3.Success) { $nat["thm"] = $m3.Groups[1].Value.ToLower() }
                } catch {}
                try {
                    $fq = & adb shell 'for f in /sys/devices/system/cpu/cpu*/cpufreq/scaling_cur_freq; do cat $f 2>/dev/null; done'
                    $fs = @()
                    foreach ($l in @($fq)) {
                        $vv = 0
                        $tt = "$l".Trim()
                        if ([int]::TryParse($tt, [ref]$vv) -and $vv -gt 0) { $fs += $vv }
                    }
                    if ($fs.Count -gt 0) {
                        $nat["fmin"] = ($fs | Measure-Object -Minimum).Minimum
                        $nat["fmax"] = ($fs | Measure-Object -Maximum).Maximum
                    }
                } catch {}
                try {
                    $gx = (& adb shell dumpsys gfxinfo $Package) -join "`n"
                    $m4 = [regex]::Match($gx, "Janky frames:\s+\d+\s+\(([\d.]+)%\)")
                    if ($m4.Success) { $nat["janky"] = [double]$m4.Groups[1].Value }
                    $m5 = [regex]::Match($gx, "95th percentile:\s+([\d.]+)ms")
                    if ($m5.Success) { $nat["p95"] = [double]$m5.Groups[1].Value }
                } catch {}
            }
            Append-MetricLine ($nat | ConvertTo-Json -Depth 4 -Compress)
            $totalNat++
            $lastNat = $nat

            # --- 5) status en consola ---
            $el = [int]($sw.ElapsedMilliseconds / 1000)
            $ts = [TimeSpan]::FromSeconds($el)
            $stat = "(esperando datos js...)"
            if ($lastSample) {
                $stat = "fps $($lastSample.fps) (min $($lastSample.f1)) | rAF $($lastSample.rms)ms | heap $($lastSample.hu)MB | canvas $($lastSample.cvmb)MB"
                if ($null -ne $lastSample.tl) { $stat += " | tex $($lastSample.tl) vivos | sube $($lastSample.txb)MB" }
            }
            $natTxt = ""
            if ($lastNat) {
                $natTxt = " | PSS $($lastNat['pss'])MB | cpu $($lastNat['cpu'])%"
                if ($lastNat['temp']) { $natTxt += " | $($lastNat['temp'])C" }
                if ($lastNat['fmax']) { $natTxt += " | $($lastNat['fmax'])kHz" }
            }
            $vwTxt = ""
            if ($vwWidth -gt 0) { $vwTxt = " | vw $vwWidth" }
            Say (("t+{0:00}:{1:00} | js:{2} ev:{3} nat:{4} | {5}{6}{7}" -f $ts.Minutes, $ts.Seconds, $totalJs, $totalEv, $totalNat, $stat, $natTxt, $vwTxt)) "DarkGray"

            # --- 6) dormir lo que falta del ciclo ---
            $spent  = $sw.ElapsedMilliseconds - $t0
            $sleepMs = ($pollSec * 1000) - $spent
            if ($sleepMs -lt 300) { $sleepMs = 300 }
            Start-Sleep -Milliseconds $sleepMs
        }
    }
    finally {
        Cdp-Teardown
        Append-MetricLine (@{
            type = "sessionEnd"; t = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
            js = $totalJs; ev = $totalEv; native = $totalNat
            durSec = [int]($sw.ElapsedMilliseconds / 1000)
        } | ConvertTo-Json -Compress)
        Say ""
        Say "Sesion cerrada: $totalJs muestras js + $totalEv eventos + $totalNat nativas -> $MetricLog" "Green"
        Say "Resumen rapido:  .\dev metrics-view"
        Say "Para el analisis fino, entrega metric.log completo a tu IA."
    }
}

<#
 metrics-mark
 -----------
 Anota un evento con su hora en metric.log (ej. "inicio combate", "bajon",
 "fin de combate"). Usalo desde OTRA consola mientras corre ".\dev metrics".
#>
function Cmd-MetricsMark {
    if (-not $Rest -or $Rest.Count -eq 0) {
        Fail "Uso: .\dev metrics-mark texto-del-evento   (p.ej.  .\dev metrics-mark inicio combate)"
    }
    $label = ($Rest -join " ")
    Append-MetricLine (@{
        type = "mark"; t = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds(); label = $label
    } | ConvertTo-Json -Compress)
    Say "Marca anotada en metric.log: '$label'" "Green"
}

<#
 metrics-view
 ------------
 Resumen de la(s) sesion(es) de metric.log: linea de tiempo agregada (~30s)
 + hallazgos automaticos (caida de FPS, crecimiento de heap/PSS/GPU,
 throttling termico, leaks de timers/listeners/DOM, etc).
 Uso:  .\dev metrics-view         (ultima sesion)
       .\dev metrics-view all     (todas las sesiones)
#>
function Cmd-MetricsView {
    if (-not (Test-Path $MetricLog)) { Fail "No existe $MetricLog. Graba una sesion con .\dev metrics primero." }

    $objs = [System.Collections.Generic.List[object]]::new()
    foreach ($ln in (Get-Content $MetricLog -Encoding UTF8)) {
        $t = $null
        if ($ln -and $ln.Trim()) {
            try { $t = $ln | ConvertFrom-Json } catch {}
        }
        if ($t) { $objs.Add($t) }
    }
    if ($objs.Count -eq 0) { Fail "metric.log esta vacio o no se pudo leer." }

    # Separar sesiones (cada linea type=session abre una)
    $sessions = [System.Collections.Generic.List[object]]::new()
    $curHdr = $null
    $cur = [System.Collections.Generic.List[object]]::new()
    foreach ($o in $objs) {
        if ("$($o.type)" -eq "session") {
            if ($null -ne $curHdr) { $sessions.Add(@{ hdr = $curHdr; objs = $cur }) }
            $curHdr = $o
            $cur = [System.Collections.Generic.List[object]]::new()
        } elseif ($null -ne $curHdr) {
            $cur.Add($o)
        }
    }
    if ($null -ne $curHdr) { $sessions.Add(@{ hdr = $curHdr; objs = $cur }) }
    if ($sessions.Count -eq 0) { Fail "No encontre ninguna sesion (falta la linea type=session)." }

    $viewAll = $false
    if ($Rest -and $Rest.Count -gt 0 -and "$($Rest[0])".ToLower() -eq "all") { $viewAll = $true }

    $idx0 = 0; $idx1 = $sessions.Count - 1
    if (-not $viewAll) { $idx0 = $idx1 }
    for ($si = $idx0; $si -le $idx1; $si++) {
        Show-MetricsSession ($sessions[$si]) ($si + 1) ($sessions.Count)
    }
}

function Show-MetricsSession($S, [int]$Num, [int]$Total) {
    function AvgProp($Arr, [string]$Prop) {
        $vals = @($Arr | ForEach-Object { $_.$Prop } | Where-Object { $null -ne $_ })
        if ($vals.Count -eq 0) { return $null }
        return ($vals | Measure-Object -Average).Average
    }
    function FirstProp($Arr, [string]$Prop) {
        foreach ($x in $Arr) { if ($null -ne $x.$Prop) { return $x.$Prop } }
        return $null
    }
    function LastProp($Arr, [string]$Prop) {
        $v = $null
        foreach ($x in $Arr) { if ($null -ne $x.$Prop) { $v = $x.$Prop } }
        return $v
    }
    # v2: pico de una propiedad y en que segundo ocurrio (una fuga liberada al
    # terminar el combate no se ve en first->last, pero si en el pico).
    # Devuelve @(pico, segundos) o $null.
    function PeakProp($Arr, [string]$Prop) {
        $pk = $null; $pkSec = 0
        foreach ($x in $Arr) {
            if ($null -eq $x.$Prop) { continue }
            $v = [double]$x.$Prop
            if ($null -eq $pk -or $v -gt $pk) {
                $pk = $v
                try { $pkSec = [int](([double]$x.t - $t0) / 1000) } catch { $pkSec = 0 }
            }
        }
        if ($null -eq $pk) { return $null }
        return @($pk, $pkSec)
    }
    function Out-Finding($msg, $hot) {
        if ($hot) { Say ("  [!] " + $msg) "Yellow" }
        else      { Say ("  [ ] " + $msg) "DarkGray" }
    }

    $hdr   = $S.hdr
    $items = @($S.objs)
    $js    = @($items | Where-Object { "$($_.type)" -eq "js" })
    $nat   = @($items | Where-Object { "$($_.type)" -eq "native" })
    $evs   = @($items | Where-Object { "$($_.type)" -eq "ev" })
    $marks = @($items | Where-Object { "$($_.type)" -eq "mark" })

    $when = ""
    try { $when = [DateTimeOffset]::FromUnixTimeMilliseconds([long]$hdr.t).LocalDateTime.ToString("yyyy-MM-dd HH:mm:ss") } catch {}
    Say ("=== Sesion $Num/$Total : $when  ($($hdr.device), Android $($hdr.android), pid $($hdr.pid)) ===") "Cyan"
    if ($js.Count -eq 0) {
        Say "  (sin muestras js en esta sesion)"
        Say ""
        return
    }

    $t0 = [long]$hdr.t
    $durMin = [math]::Round(([double]($js[$js.Count - 1].t) - $t0) / 60000.0, 1)
    Say ("Duracion: $durMin min | muestras js: $($js.Count) | nativas: $($nat.Count) | eventos: $($evs.Count) | sondeo: $($hdr.pollSec)s")

    # --- marcas y eventos ---
    foreach ($mk in $marks) {
        $sec = [int](([double]$mk.t - $t0) / 1000)
        Say ("  MARCA  t+{0:00}:{1:00}  {2}" -f ([math]::Floor($sec / 60)), ($sec % 60), $mk.label) "Yellow"
    }
    $wasmGrows = @($evs | Where-Object { "$($_.ev)" -eq "wasm-grow" })
    if ($wasmGrows.Count -gt 0) {
        Say ("  EVENTO wasm-grow x$($wasmGrows.Count) (ultimo: $($wasmGrows[$wasmGrows.Count-1].kb) KB)") "Yellow"
    }
    $ctxLost = @($evs | Where-Object { "$($_.ev)" -eq "webglcontextlost" })
    if ($ctxLost.Count -gt 0) { Say "  EVENTO webglcontextlost x$($ctxLost.Count) (GPU reinicio el contexto)" "Yellow" }
    $jsErr = @($evs | Where-Object { "$($_.ev)" -eq "js-error" })
    if ($jsErr.Count -gt 0) { Say ("  EVENTO js-error x$($jsErr.Count) (ej: $($jsErr[0].msg))") "Yellow" }

    # --- linea de tiempo agregada (~30s por fila) ---
    Say ""
    Say ("{0,-7} {1,10} {2,4} {3,7} {4,8} {5,7} {6,6} {7,6} {8,9} {9,6} {10,6}" -f "t+", "fps(min)", "lt", "heapMB", "pssMB", "gfxMB", "cpu%", "tempC", "MHz-max", "texL", "upMB")
    $bucketMs = 30000
    $maxBucket = [int](([double]($js[$js.Count - 1].t) - $t0) / $bucketMs) + 1
    for ($bi = 0; $bi -le $maxBucket; $bi++) {
        $bStart = $bi * $bucketMs
        $bEnd   = $bStart + $bucketMs
        $bj = @($js | Where-Object { (([double]$_.t - $t0) -ge $bStart) -and (([double]$_.t - $t0) -lt $bEnd) })
        if ($bj.Count -eq 0) { continue }
        $bn = @($nat | Where-Object { (([double]$_.t - $t0) -ge $bStart) -and (([double]$_.t - $t0) -lt $bEnd) })
        $fpsAvg = [math]::Round((AvgProp $bj "fps"), 0)
        $fpsMin = [math]::Round((AvgProp $bj "f1"), 0)
        $ltSum  = 0
        foreach ($x in $bj) { if ($null -ne $x.lt) { $ltSum += [int]$x.lt } }
        $huLast = LastProp $bj "hu"
        $pssV = ""; $gfxV = ""; $cpuV = ""; $tmpV = ""; $fxV = ""; $texV = ""; $upV = ""
        if ($bn.Count -gt 0) {
            $pssV = [math]::Round((AvgProp $bn "pss"), 0)
            $gfxV = [math]::Round((AvgProp $bn "gfx"), 0)
            $cpuV = [math]::Round((AvgProp $bn "cpu"), 0)
            $tmpV = [math]::Round((AvgProp $bn "temp"), 1)
            $fxA  = AvgProp $bn "fmax"
            if ($fxA) { $fxV = [math]::Round($fxA / 1000, 0) }
        }
        # v2: texturas vivas y MB subidos a la GPU (sesiones v1 no los tienen)
        $texA = AvgProp $bj "tl"
        if ($null -ne $texA) {
            $texV = [math]::Round($texA, 0)
            $upV  = [math]::Round((AvgProp $bj "txb"), 1)
        }
        $sec = [int]($bStart / 1000)
        Say ("{0,-7} {1,10} {2,4} {3,7} {4,8} {5,7} {6,6} {7,6} {8,9} {9,6} {10,6}" -f `
            ("{0:00}:{1:00}" -f ([math]::Floor($sec / 60)), ($sec % 60)), `
            ("$fpsAvg ($fpsMin)"), $ltSum, $huLast, $pssV, $gfxV, $cpuV, $tmpV, $fxV, $texV, $upV) "White"
    }

    # --- hallazgos ---
    Say ""
    Say "Hallazgos ([!] = relevante):" "Cyan"
    $n = $js.Count
    $half = [Math]::Max(1, [int]($n / 2))
    $firstJs = @($js | Select-Object -First $half)
    $lastJs  = @($js | Select-Object -Last  $half)

    $fpsA = [math]::Round((AvgProp $firstJs "fps"), 1); $fpsB = [math]::Round((AvgProp $lastJs "fps"), 1)
    $drop = 0
    if ($fpsA -and $fpsA -gt 0) { $drop = [math]::Round((($fpsA - $fpsB) / $fpsA) * 100, 0) }
    Out-Finding ("FPS: media 1a mitad $fpsA -> 2a mitad $fpsB ($drop%)") ($drop -ge 20)

    $f1A = [math]::Round((AvgProp $firstJs "f1"), 1); $f1B = [math]::Round((AvgProp $lastJs "f1"), 1)
    $drop1 = 0
    if ($f1A -and $f1A -gt 0) { $drop1 = [math]::Round((($f1A - $f1B) / $f1A) * 100, 0) }
    Out-Finding ("Peor segundo (f1): $f1A -> $f1B ($drop1%)") ($drop1 -ge 25)

    $rmsA = [math]::Round((AvgProp $firstJs "rms"), 1); $rmsB = [math]::Round((AvgProp $lastJs "rms"), 1)
    $rmsGrow = 0
    if ($rmsA -and $rmsA -gt 0) { $rmsGrow = [math]::Round(($rmsB / $rmsA) * 100, 0) }
    Out-Finding ("Trabajo por frame (ms rAF): $rmsA -> $rmsB por ventana ($rmsGrow%)") (($rmsGrow -ge 150) -and ($rmsB -gt 5))

    $huA = FirstProp $js "hu"; $huB = LastProp $js "hu"
    $heapSlope = 0
    if ($null -ne $huA -and $huA -ge 0 -and $null -ne $huB -and $durMin -gt 0) {
        $heapSlope = [math]::Round(($huB - $huA) / $durMin, 1)
    }
    if ($null -ne $huA -and $huA -ge 0) {
        Out-Finding ("Heap JS: $huA -> $huB MB ($heapSlope MB/min)") ($heapSlope -ge 1)
    }

    $domA = FirstProp $js "dom"; $domB = LastProp $js "dom"
    if ($null -ne $domA -and $domA -gt 0) {
        Out-Finding ("Nodos DOM: $domA -> $domB") (($domB - $domA) -gt 200)
    }

    $cvA = FirstProp $js "cvmb"; $cvB = LastProp $js "cvmb"
    if ($null -ne $cvA -and $cvA -ge 0) {
        Out-Finding ("Canvas backing-store: $cvA -> $cvB MB") (($cvB - $cvA) -gt 20)
    }

    $tsA = FirstProp $js "ts"; $tsB = LastProp $js "ts"
    $tiA = FirstProp $js "ti"; $tiB = LastProp $js "ti"
    if ($null -ne $tsA) {
        Out-Finding ("Timers activos (setTimeout/interval): $tsA/$tiA -> $tsB/$tiB") ((($tsB - $tsA) -gt 10) -or (($tiB - $tiA) -gt 5))
    }

    $lnA = FirstProp $js "ln"; $lnB = LastProp $js "ln"
    if ($null -ne $lnA) {
        $pkL = PeakProp $js "ln"
        $lnPeak = 0
        if ($pkL) { $lnPeak = $pkL[0] }
        Out-Finding ("Listeners netos: $lnA -> $lnB (pico $lnPeak)") ((($lnB - $lnA) -gt 100) -or (($lnPeak - $lnA) -gt 500))
    }

    # ---- v2: atribucion WebGL y listeners ----
    $texSlope = 0; $fbSlope = 0; $texGrow = 0; $fbGrow = 0
    $texLA = FirstProp $js "tl"; $texLB = LastProp $js "tl"
    if ($null -ne $texLA) {
        $pkT = PeakProp $js "tl"
        if ($durMin -gt 0) { $texSlope = [math]::Round(($texLB - $texLA) / $durMin, 1) }
        $pkTxt = ""
        if ($pkT) {
            $texGrow = [double]$pkT[0] - [double]$texLA
            $pkRate = 0
            if ($pkT[1] -gt 10) { $pkRate = [math]::Round($texGrow / ($pkT[1] / 60), 1) }
            $pkTxt = (" (pico {0} en t+{1:00}:{2:00}, +{3}/min hasta el pico)" -f $pkT[0], [math]::Floor($pkT[1] / 60), ($pkT[1] % 60), $pkRate)
        }
        Out-Finding ("Texturas WebGL vivas: $texLA -> $texLB$pkTxt") (($texGrow -ge 50) -or ($texSlope -ge 2))
    }
    $fbLA = FirstProp $js "fl"; $fbLB = LastProp $js "fl"
    if ($null -ne $fbLA) {
        $pkF = PeakProp $js "fl"
        if ($durMin -gt 0) { $fbSlope = [math]::Round(($fbLB - $fbLA) / $durMin, 1) }
        $pkFTxt = ""
        if ($pkF) {
            $fbGrow = [double]$pkF[0] - [double]$fbLA
            $pkFRate = 0
            if ($pkF[1] -gt 10) { $pkFRate = [math]::Round($fbGrow / ($pkF[1] / 60), 1) }
            $pkFTxt = (" (pico {0} en t+{1:00}:{2:00})" -f $pkF[0], [math]::Floor($pkF[1] / 60), ($pkF[1] % 60))
        }
        Out-Finding ("Framebuffers WebGL vivos: $fbLA -> $fbLB$pkFTxt") (($fbGrow -ge 10) -or ($fbSlope -ge 1))
    }
    $upTotal = 0.0
    foreach ($x in $js) {
        if ($null -ne $x.txb) { $upTotal += [double]$x.txb }
        if ($null -ne $x.tsxb) { $upTotal += [double]$x.tsxb }
    }
    if ($upTotal -gt 0 -and $durMin -gt 0) {
        $upRate = [math]::Round($upTotal / $durMin, 0)
        Out-Finding ("Subidas a GPU (texImage+texSub): $upTotal MB en total ($upRate MB/min)") ($upRate -ge 120)
    }
    $ltgLast = LastProp $js "ltg"
    if ($ltgLast) { Out-Finding ("Listeners por objetivo (ultima ventana): $ltgLast") $false }
    $lteLast = LastProp $js "lte"
    if ($lteLast) { Out-Finding ("Tipos en window/document (ultima ventana): $lteLast") $false }

    $wmbA = FirstProp $js "wmb"; $wmbB = LastProp $js "wmb"
    if ($null -ne $wmbA -and $wmbA -ge 0) {
        Out-Finding ("Memoria WASM del emulador: $wmbA -> $wmbB MB") (($wmbB - $wmbA) -gt 8)
    }

    $gcTotal = 0
    foreach ($x in $js) { if ($null -ne $x.gc) { $gcTotal += [int]$x.gc } }
    Out-Finding ("GCs mayores detectados: $gcTotal") ($gcTotal -gt ($n / 3))

    $tempA = $null; $tempB = $null; $fxDrop = 0; $pssSlope = 0
    if ($nat.Count -gt 0) {
        $halfN = [Math]::Max(1, [int]($nat.Count / 2))
        $firstNat = @($nat | Select-Object -First $halfN)
        $lastNat  = @($nat | Select-Object -Last  $halfN)

        $pssA = [math]::Round((AvgProp $firstNat "pss"), 0); $pssB = [math]::Round((AvgProp $lastNat "pss"), 0)
        if ($pssA -and $durMin -gt 0) { $pssSlope = [math]::Round(($pssB - $pssA) / $durMin, 1) }
        if ($pssA) { Out-Finding ("PSS total: $pssA -> $pssB MB ($pssSlope MB/min)") ($pssSlope -ge 5) }

        $gfxA = [math]::Round((AvgProp $firstNat "gfx"), 0); $gfxB = [math]::Round((AvgProp $lastNat "gfx"), 0)
        $gfxSlope = 0
        if ($gfxA -and $durMin -gt 0) { $gfxSlope = [math]::Round(($gfxB - $gfxA) / $durMin, 1) }
        if ($gfxA) { Out-Finding ("Memoria Graphics/GPU: $gfxA -> $gfxB MB ($gfxSlope MB/min)") ($gfxSlope -ge 2) }

        $cpuA = [math]::Round((AvgProp $firstNat "cpu"), 1); $cpuB = [math]::Round((AvgProp $lastNat "cpu"), 1)
        if ($cpuA -ne $null) { Out-Finding ("CPU (app+renderer): $cpuA% -> $cpuB%") (($cpuB - $cpuA) -ge 10) }
        $cmB = LastProp $nat "cpuM"; $crB = LastProp $nat "cpuR"
        if ($null -ne $cmB) { Out-Finding ("CPU ultima muestra: main $cmB% + renderer $crB% (de un nucleo)") $false }

        $tempA = FirstProp $nat "temp"; $tempB = LastProp $nat "temp"
        if ($null -ne $tempA) { Out-Finding ("Temperatura bateria: $tempA -> $tempB C") (($tempB - $tempA) -ge 6) }

        $fxA = [math]::Round((AvgProp $firstNat "fmax"), 0); $fxB = [math]::Round((AvgProp $lastNat "fmax"), 0)
        if ($fxA -and $fxA -gt 0) {
            $fxDrop = [math]::Round((($fxA - $fxB) / $fxA) * 100, 0)
            Out-Finding ("Frecuencia CPU maxima: $fxA -> $fxB kHz (-$fxDrop%)") ($fxDrop -ge 20)
        }

        $thm = LastProp $nat "thm"
        if ($thm -and $thm -ne "none") { Out-Finding ("Estado termico reportado: $thm") $true }
    }

    # --- pista de diagnostico ---
    if (($drop -ge 20) -or ($drop1 -ge 25)) {
        Say ""
        Say "Pistas:" "Cyan"
        if (($fxDrop -ge 20) -or (($null -ne $tempA) -and (($tempB - $tempA) -ge 6))) {
            Say "  - FPS caen con temperatura subiendo y/o frecuencia CPU cayendo => throttling termico."
        }
        if (($heapSlope -ge 1) -or ($pssSlope -ge 5)) {
            Say "  - La memoria crece de forma sostenida => posible leak (heap/DOM/GPU)."
        }
        if (($rmsGrow -ge 150) -or (($cpuA -ne $null) -and (($cpuB - $cpuA) -ge 10))) {
            Say "  - El trabajo por frame crece => el juego/emulador acumula trabajo por frame."
        }
        if (($texGrow -ge 50) -or ($fbGrow -ge 10)) {
            Say "  - Objetos GL vivos creciendo => el juego crea texturas/framebuffers sin liberarlos."
        }
        if (($texGrow -lt 10) -and ($fbGrow -lt 5) -and ($gfxSlope -ge 2)) {
            Say "  - gfx crece SIN objetos GL vivos creciendo => acumulacion interna del renderer (cache de raster/texturas), no del juego."
        }
    }
    Say ""
    Say "Para el analisis fino entrega metric.log completo a tu IA." "DarkGray"
    Say ""
}

# ---------- dispatch ----------

switch ($Command.ToLower()) {
    "help"       { Cmd-Help }
    "-h"         { Cmd-Help }
    "--help"     { Cmd-Help }
    "doctor"     { Cmd-Doctor }
    "run"        { Cmd-Run }
    "build"      { Cmd-Build }
    "install"    { Cmd-Install }
    "release"    { Cmd-Release }
    "apk"        { Cmd-Apk }
    "clean"      { Cmd-Clean }
    "uninstall"  { Cmd-Uninstall }
    "launch"     { Cmd-Launch }
    "stop"       { Cmd-Stop }
    "restart"    { Cmd-Restart }
    "logs"       { Cmd-Logs }
    "logs-all"   { Cmd-LogsAll }
    "inspect"    { Cmd-Inspect }
    "shot"       { Cmd-Shot }
    "shot-html"  { Cmd-ShotHtml }
    "clear"      { Cmd-Clear }
    "metrics"      { Cmd-Metrics }
    "metrics-mark" { Cmd-MetricsMark }
    "metrics-view" { Cmd-MetricsView }
    "minify"     { Cmd-Minify }
    "sandbox"    { Cmd-Sandbox }
    "devices"    { Cmd-Devices }
    "pair"       { Cmd-Pair }
    "connect"    { Cmd-Connect }
    "disconnect" { Cmd-Disconnect }
    "shot-html-desktop" { Cmd-ShotHtmlDesktop }
    default      { Write-Host "Comando desconocido: $Command" -ForegroundColor Red; Cmd-Help; exit 1 }
}