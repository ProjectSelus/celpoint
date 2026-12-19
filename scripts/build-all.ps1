[CmdletBinding()]
param(
    [switch]$SkipWebTests,
    [switch]$SkipAndroidTests
)

$ErrorActionPreference = "Stop"

$RepoRoot = Split-Path -Parent $PSScriptRoot
$WebDir = Join-Path $RepoRoot "web-dashboard"
$AndroidDir = Join-Path $RepoRoot "android-app"
$WebAssetsDir = Join-Path $AndroidDir "app\src\main\assets\web"
$ToolchainDir = "$env:LOCALAPPDATA\Celpoint"

function Write-Step([string]$msg) {
    Write-Host "`n=== [Celpoint Build] $msg ===" -ForegroundColor Cyan
}

# 1. Resolver JAVA_HOME e ANDROID_HOME
if (-not $env:JAVA_HOME -or -not (Test-Path (Join-Path $env:JAVA_HOME "bin\java.exe"))) {
    $fallbackJdk = Join-Path $ToolchainDir "jdk-17"
    if (Test-Path (Join-Path $fallbackJdk "bin\java.exe")) {
        $env:JAVA_HOME = $fallbackJdk
    } else {
        throw "JAVA_HOME nao definido. Execute .\scripts\setup-dev-env.ps1 -Install primeiro."
    }
}
$env:Path = "$(Join-Path $env:JAVA_HOME 'bin');$env:Path"

if (-not $env:ANDROID_HOME -or -not (Test-Path $env:ANDROID_HOME)) {
    $fallbackSdk = "$env:LOCALAPPDATA\Android\Sdk"
    if (Test-Path $fallbackSdk) {
        $env:ANDROID_HOME = $fallbackSdk
    } else {
        throw "ANDROID_HOME nao definido. Execute .\scripts\setup-dev-env.ps1 -Install primeiro."
    }
}

# 2. Build do Web Dashboard
Write-Step "1/3 — Compilando web-dashboard"
Push-Location $WebDir
try {
    if (-not (Test-Path (Join-Path $WebDir "node_modules"))) {
        Write-Host "Instalando dependencias npm..."
        & npm ci
        if ($LASTEXITCODE -ne 0) { throw "npm ci falhou com codigo $LASTEXITCODE" }
    }
    if (-not $SkipWebTests) {
        & npm run test
        if ($LASTEXITCODE -ne 0) { throw "Testes do web-dashboard falharam com codigo $LASTEXITCODE" }
    }
    & npm run build
    if ($LASTEXITCODE -ne 0) { throw "Build do web-dashboard falhou com codigo $LASTEXITCODE" }
} finally {
    Pop-Location
}

# 3. Sincronizar bundle web para assets do Android
Write-Step "2/3 — Sincronizando bundle web para android-app/app/src/main/assets/web"
$DistDir = Join-Path $WebDir "dist"
if (-not (Test-Path $DistDir)) {
    throw "Diretorio dist nao encontrado em $DistDir"
}
if (Test-Path $WebAssetsDir) {
    Remove-Item -Path $WebAssetsDir -Recurse -Force
}
New-Item -ItemType Directory -Path $WebAssetsDir -Force | Out-Null
Copy-Item -Path (Join-Path $DistDir "*") -Destination $WebAssetsDir -Recurse -Force

# 4. Gerar local.properties e compilar APK Android
Write-Step "3/3 — Testando e compilando APK Android"
$escapedSdk = $env:ANDROID_HOME.Replace("\", "\\")
Set-Content -Path (Join-Path $AndroidDir "local.properties") -Value "sdk.dir=$escapedSdk" -Encoding ASCII

Push-Location $AndroidDir
try {
    $gradlew = Join-Path $AndroidDir "gradlew.bat"
    if (-not (Test-Path $gradlew)) {
        $gradleBin = Join-Path $ToolchainDir "gradle-8.10.2\bin\gradle.bat"
        if (-not (Test-Path $gradleBin)) {
            $cmd = Get-Command gradle -ErrorAction SilentlyContinue
            if ($cmd) { $gradleBin = $cmd.Source }
        }
        if (-not $gradleBin -or -not (Test-Path $gradleBin)) {
            throw "gradlew.bat nao encontrado e Gradle nao esta instalado. Execute .\scripts\setup-dev-env.ps1 -Install."
        }
        Write-Host "Gerando Gradle Wrapper 8.10.2..."
        & $gradleBin wrapper --gradle-version 8.10.2
        if ($LASTEXITCODE -ne 0) { throw "Falha ao gerar Gradle Wrapper." }
    }

    if ($SkipAndroidTests) {
        & $gradlew assembleDebug
    } else {
        & $gradlew test testDebugUnitTest assembleDebug
    }
    if ($LASTEXITCODE -ne 0) { throw "Build Gradle falhou com codigo $LASTEXITCODE" }
} finally {
    Pop-Location
}

$apkPath = Join-Path $AndroidDir "app\build\outputs\apk\debug\app-debug.apk"
if (Test-Path $apkPath) {
    Write-Host "`n[SUCESSO] APK gerado em: $apkPath" -ForegroundColor Green
} else {
    throw "Build concluiu mas APK nao foi encontrado em $apkPath"
}
