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

# ---------- helpers ----------

function Say($msg, $color = "Cyan") { Write-Host ">> $msg" -ForegroundColor $color }
function Fail($msg) { Write-Host "ERROR: $msg" -ForegroundColor Red; exit 1 }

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
    "minify"     { Cmd-Minify }
    "sandbox"    { Cmd-Sandbox }
    "devices"    { Cmd-Devices }
    "pair"       { Cmd-Pair }
    "connect"    { Cmd-Connect }
    "disconnect" { Cmd-Disconnect }
    "shot-html-desktop" { Cmd-ShotHtmlDesktop }
    default      { Write-Host "Comando desconocido: $Command" -ForegroundColor Red; Cmd-Help; exit 1 }
}