<#
 dev.ps1 - CLI todo-en-uno para ffta2-android-wrapper (sin Android Studio abierto)
 Ponlo en la raiz del proyecto (junto a android-app\ y patch-server\).
 Uso:  .\dev.ps1 <comando>      o      dev <comando>   (via dev.bat)
#>

param(
    [Parameter(Position = 0)][string]$Command = "help",
    [Parameter(Position = 1, ValueFromRemainingArguments = $true)][string[]]$Rest
)

$ErrorActionPreference = "Stop"

$Root      = $PSScriptRoot
$AppDir    = Join-Path $Root "android-app"
$ServerDir = Join-Path $Root "patch-server"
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

function Setup-Env {
    # SDK
    $sdk = $env:ANDROID_HOME
    if (-not $sdk) { $sdk = $env:ANDROID_SDK_ROOT }
    if (-not $sdk) { $sdk = Get-Prop (Join-Path $AppDir "local.properties") "sdk.dir" }
    if (-not $sdk) { $sdk = Join-Path $env:LOCALAPPDATA "Android\Sdk" }
    if (-not (Test-Path $sdk)) { Fail "No encuentro el Android SDK. Define ANDROID_HOME o revisa android-app\local.properties" }
    $env:ANDROID_HOME = $sdk
    $env:ANDROID_SDK_ROOT = $sdk

    # Java (JDK 17)
    if (-not $env:JAVA_HOME -or -not (Test-Path (Join-Path $env:JAVA_HOME "bin\java.exe"))) {
        $jh = Get-Prop (Join-Path $AppDir ".gradle\config.properties") "java.home"
        if (-not $jh -or -not (Test-Path $jh)) { $jh = "C:\Program Files\Android\Android Studio\jbr" }
        if (Test-Path (Join-Path $jh "bin\java.exe")) { $env:JAVA_HOME = $jh }
        elseif (-not (Get-Command java -ErrorAction SilentlyContinue)) {
            Fail "No encuentro Java 17. Instala con: winget install Microsoft.OpenJDK.17"
        }
    }
    if ($env:JAVA_HOME) { $env:Path = "$($env:JAVA_HOME)\bin;$($env:Path)" }

    # adb
    $pt = Join-Path $sdk "platform-tools"
    if (Test-Path (Join-Path $pt "adb.exe")) { $env:Path = "$pt;$($env:Path)" }
    if (-not (Get-Command adb -ErrorAction SilentlyContinue)) {
        Fail "No encuentro adb. Instala con: winget install Google.PlatformTools"
    }
}

function Gradle {
    param([string[]]$GradleArgs)
    $gw = Join-Path $AppDir "gradlew.bat"
    if (-not (Test-Path $gw)) { Fail "No existe $gw" }
    $jar = Join-Path $AppDir "gradle\wrapper\gradle-wrapper.jar"
    if (-not (Test-Path $jar)) {
        Fail "Falta gradle\wrapper\gradle-wrapper.jar. Regeneralo con: cd android-app; gradle wrapper (o copialo de otra maquina)"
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

function Get-LanIP {
    $ip = Get-NetIPAddress -AddressFamily IPv4 -ErrorAction SilentlyContinue |
        Where-Object { $_.IPAddress -notmatch "^(127\.|169\.254\.)" -and $_.InterfaceAlias -notmatch "vEthernet|VirtualBox|VMware|Loopback" } |
        Select-Object -First 1 -ExpandProperty IPAddress
    return $ip
}

# ---------- comandos ----------

function Cmd-Help {
@"

  dev - ffta2-android-wrapper

  Compilar / instalar
    run              Compila + instala + abre la app en el telefono   (el de todos los dias)
    build            Compila el APK debug
    install          Compila + instala (sin abrir)
    release          Compila APK release
    apk              Compila y copia el APK a .\apk\ffta2-debug.apk
    clean            gradlew clean
    uninstall        Desinstala la app del telefono

  App en el telefono
    launch           Abre la app
    stop             Cierra la app
    restart          Cierra y vuelve a abrir (para recargar patch.js)
    logs             Logcat solo de tu app (Ctrl+C para salir)
    logs-all         Logcat completo con filtro opcional:  .\dev logs-all chromium
    shot             Captura de pantalla -> .\screenshot.png
    clear            Borra los datos de la app (resetea la URL del patch, sesion, etc.)

  Dispositivo
    devices          Lista dispositivos adb
    pair             Vincula por Wi-Fi (Depuracion inalambrica -> codigo)
    connect IP:PORT  Conecta por Wi-Fi
    disconnect       Desconecta dispositivos Wi-Fi

  Patch server
    server           Levanta el patch-server (Node, puerto 8787)
    ip               Muestra la URL del patch.js para pegar en la app
    all              Abre el server en otra ventana + run

  Otros
    doctor           Revisa Java, SDK, adb, Node y dispositivo
    help             Esta ayuda

"@ | Write-Host
}

function Cmd-Doctor {
    Setup-Env
    Say "ANDROID_HOME = $env:ANDROID_HOME" "Green"
    Say "JAVA_HOME    = $env:JAVA_HOME" "Green"
    & java -version 2>&1 | ForEach-Object { Write-Host "   $_" }
    & adb version | Select-Object -First 1 | ForEach-Object { Write-Host "   $_" }
    if (Get-Command node -ErrorAction SilentlyContinue) { Say "Node $(node -v)" "Green" } else { Say "Node NO encontrado" "Yellow" }
    Say "Dispositivos:"
    & adb devices
    $ip = Get-LanIP
    if ($ip) { Say "IP del PC: $ip  ->  http://${ip}:8787/patch.js" "Green" }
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
    # Si el PID usa varios procesos, nos quedamos con el primero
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
    $out = Join-Path $Root "screenshot.png"
    # exec-out evita corrupcion de binario en PowerShell: usamos cmd
    cmd /c "adb exec-out screencap -p > `"$out`""
    Say "Guardada en $out" "Green"
}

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

function Ensure-Node {
    if (-not (Get-Command node -ErrorAction SilentlyContinue)) { Fail "Node.js no esta instalado (winget install OpenJS.NodeJS.LTS)" }
}

function Cmd-Server {
    Ensure-Node
    Push-Location $ServerDir
    try {
        Say "Patch server (Ctrl+C para detener)..." "Green"
        & node server.js
    } finally { Pop-Location }
}

function Cmd-Ip {
    $ip = Get-LanIP
    if ($ip) { Say "Pega esto en la app (o pulsacion larga sobre la web):" ; Write-Host "   http://${ip}:8787/patch.js" -ForegroundColor Green }
    else { Fail "No pude detectar tu IP local." }
}

function Cmd-All {
    Ensure-Node
    Say "Abriendo patch-server en otra ventana..."
    Start-Process powershell -ArgumentList "-NoExit", "-NoProfile", "-Command", "Set-Location '$ServerDir'; node server.js"
    Cmd-Run
    Cmd-Ip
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
    "shot"       { Cmd-Shot }
    "clear"      { Cmd-Clear }
    "devices"    { Cmd-Devices }
    "pair"       { Cmd-Pair }
    "connect"    { Cmd-Connect }
    "disconnect" { Cmd-Disconnect }
    "server"     { Cmd-Server }
    "ip"         { Cmd-Ip }
    "all"        { Cmd-All }
    default      { Write-Host "Comando desconocido: $Command" -ForegroundColor Red; Cmd-Help; exit 1 }
}
