[CmdletBinding()]
param(
    [switch]$CheckOnly,
    [switch]$Install,
    [string]$ToolchainDir = "$env:LOCALAPPDATA\Celpoint",
    [string]$SdkDir = "$env:LOCALAPPDATA\Android\Sdk"
)

$ErrorActionPreference = "Stop"
$ProgressPreference = "SilentlyContinue"
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12

function Download-FileFast([string]$url, [string]$outFile) {
    $curl = Get-Command curl.exe -ErrorAction SilentlyContinue
    if ($curl) {
        & $curl.Source -fL --retry 3 --connect-timeout 20 -o $outFile $url
        if ($LASTEXITCODE -eq 0 -and (Test-Path $outFile) -and ((Get-Item $outFile).Length -gt 0)) {
            return
        }
    }
    Invoke-WebRequest -Uri $url -OutFile $outFile -UseBasicParsing
}

function Write-Info([string]$msg) {
    Write-Host "[Celpoint Setup] $msg" -ForegroundColor Cyan
}

function Write-Ok([string]$msg) {
    Write-Host "[OK] $msg" -ForegroundColor Green
}

function Write-WarnMsg([string]$msg) {
    Write-Host "[WARN] $msg" -ForegroundColor Yellow
}

function Resolve-JavaHome {
    if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\java.exe"))) {
        return $env:JAVA_HOME
    }
    $localJdk = Join-Path $ToolchainDir "jdk-17"
    if (Test-Path (Join-Path $localJdk "bin\java.exe")) {
        return $localJdk
    }
    $cmd = Get-Command java -ErrorAction SilentlyContinue
    if ($cmd) {
        return (Split-Path (Split-Path $cmd.Source -Parent) -Parent)
    }
    return $null
}

function Resolve-SdkDir {
    if ($env:ANDROID_HOME -and (Test-Path $env:ANDROID_HOME)) {
        return $env:ANDROID_HOME
    }
    if ($env:ANDROID_SDK_ROOT -and (Test-Path $env:ANDROID_SDK_ROOT)) {
        return $env:ANDROID_SDK_ROOT
    }
    if (Test-Path $SdkDir) {
        return $SdkDir
    }
    return $null
}

function Resolve-GradleBin {
    $localGradle = Join-Path $ToolchainDir "gradle-8.10.2\bin\gradle.bat"
    if (Test-Path $localGradle) {
        return $localGradle
    }
    $cmd = Get-Command gradle -ErrorAction SilentlyContinue
    if ($cmd) {
        return $cmd.Source
    }
    return $null
}

function Add-UserPathEntry([string]$entry) {
    if (-not (Test-Path $entry)) { return }
    $current = [Environment]::GetEnvironmentVariable("Path", "User")
    if (-not $current) { $current = "" }
    $parts = $current -split ";" | Where-Object { $_ -ne "" }
    if ($parts -notcontains $entry) {
        $newPath = ($parts + $entry) -join ";"
        [Environment]::SetEnvironmentVariable("Path", $newPath, "User")
        Write-Info "Adicionado ao PATH do usuario: $entry"
    }
    if (($env:Path -split ";") -notcontains $entry) {
        $env:Path = "$entry;$env:Path"
    }
}

Write-Info "Verificando ferramentas do ambiente Celpoint..."

$nodeCmd = Get-Command node -ErrorAction SilentlyContinue
$npmCmd = Get-Command npm -ErrorAction SilentlyContinue
if ($nodeCmd -and $npmCmd) {
    Write-Ok "Node.js $(& node --version) / npm $(& npm --version)"
} else {
    Write-WarnMsg "Node.js / npm nao encontrados no PATH."
}

$javaHome = Resolve-JavaHome
if ($javaHome) {
    Write-Ok "Java encontrado em: $javaHome"
} else {
    Write-WarnMsg "JDK 17 nao encontrado."
}

$resolvedSdk = Resolve-SdkDir
$sdkManagerPath = $null
if ($resolvedSdk) {
    $candidate = Join-Path $resolvedSdk "cmdline-tools\latest\bin\sdkmanager.bat"
    if (Test-Path $candidate) {
        $sdkManagerPath = $candidate
        Write-Ok "Android SDK CLI encontrado em: $resolvedSdk"
    } else {
        Write-WarnMsg "Pasta SDK existe ($resolvedSdk), mas cmdline-tools\latest nao foi encontrado."
    }
} else {
    Write-WarnMsg "Android SDK nao encontrado."
}

$gradleBin = Resolve-GradleBin
if ($gradleBin) {
    Write-Ok "Gradle encontrado em: $gradleBin"
} else {
    Write-WarnMsg "Gradle 8.10.2 nao encontrado (necessario apenas para bootstrap do wrapper)."
}

if ($CheckOnly -or (-not $Install)) {
    Write-Info "Modo de verificacao finalizado. Execute com -Install para instalar dependencias ausentes."
    exit 0
}

if (-not (Test-Path $ToolchainDir)) {
    New-Item -ItemType Directory -Path $ToolchainDir -Force | Out-Null
}

# 1. Instalar JDK 17 portatil (Adoptium Eclipse Temurin) sem necessidade de Admin
if (-not $javaHome) {
    Write-Info "Baixando Eclipse Temurin JDK 17 (x64 Windows ZIP)..."
    $jdkZip = Join-Path $ToolchainDir "temurin-jdk17.zip"
    $jdkExtractTmp = Join-Path $ToolchainDir "jdk-17-tmp"
    $jdkTarget = Join-Path $ToolchainDir "jdk-17"
    $adoptiumUrl = "https://api.adoptium.net/v3/binary/latest/17/ga/windows/x64/jdk/hotspot/normal/eclipse"

    Download-FileFast $adoptiumUrl $jdkZip
    if (Test-Path $jdkExtractTmp) { Remove-Item $jdkExtractTmp -Recurse -Force }
    Expand-Archive -Path $jdkZip -DestinationPath $jdkExtractTmp -Force

    $extractedFolder = Get-ChildItem -Path $jdkExtractTmp -Directory | Select-Object -First 1
    if (-not $extractedFolder) {
        throw "Falha ao extrair JDK 17 de $jdkZip"
    }
    if (Test-Path $jdkTarget) { Remove-Item $jdkTarget -Recurse -Force }
    Move-Item -Path $extractedFolder.FullName -Destination $jdkTarget
    Remove-Item $jdkExtractTmp -Recurse -Force
    Remove-Item $jdkZip -Force

    $javaHome = $jdkTarget
    Write-Ok "JDK 17 instalado em $javaHome"
}

[Environment]::SetEnvironmentVariable("JAVA_HOME", $javaHome, "User")
$env:JAVA_HOME = $javaHome
Add-UserPathEntry (Join-Path $javaHome "bin")

# 2. Instalar Android SDK Command-Line Tools + platform-tools + android-35
if (-not $resolvedSdk) {
    $resolvedSdk = $SdkDir
}
if (-not (Test-Path $resolvedSdk)) {
    New-Item -ItemType Directory -Path $resolvedSdk -Force | Out-Null
}

$cmdlineLatest = Join-Path $resolvedSdk "cmdline-tools\latest"
$sdkManagerPath = Join-Path $cmdlineLatest "bin\sdkmanager.bat"

if (-not (Test-Path $sdkManagerPath)) {
    Write-Info "Baixando Android SDK Command-Line Tools..."
    $cmdlineZip = Join-Path $ToolchainDir "cmdline-tools.zip"
    $cmdlineTmp = Join-Path $ToolchainDir "cmdline-tmp"
    $cmdlineUrl = "https://dl.google.com/android/repository/commandlinetools-win-11076708_latest.zip"

    Download-FileFast $cmdlineUrl $cmdlineZip
    if (Test-Path $cmdlineTmp) { Remove-Item $cmdlineTmp -Recurse -Force }
    Expand-Archive -Path $cmdlineZip -DestinationPath $cmdlineTmp -Force

    $cmdlineParent = Join-Path $resolvedSdk "cmdline-tools"
    if (-not (Test-Path $cmdlineParent)) {
        New-Item -ItemType Directory -Path $cmdlineParent -Force | Out-Null
    }
    if (Test-Path $cmdlineLatest) { Remove-Item $cmdlineLatest -Recurse -Force }
    $innerCmdline = Join-Path $cmdlineTmp "cmdline-tools"
    if (-not (Test-Path $innerCmdline)) {
        throw "Estrutura inesperada no zip do Android Command-Line Tools."
    }
    Move-Item -Path $innerCmdline -Destination $cmdlineLatest
    Remove-Item $cmdlineTmp -Recurse -Force
    Remove-Item $cmdlineZip -Force
    Write-Ok "Android Command-Line Tools extraido em $cmdlineLatest"
}

[Environment]::SetEnvironmentVariable("ANDROID_HOME", $resolvedSdk, "User")
$env:ANDROID_HOME = $resolvedSdk
Add-UserPathEntry (Join-Path $resolvedSdk "platform-tools")
Add-UserPathEntry (Join-Path $cmdlineLatest "bin")

$platformDir = Join-Path $resolvedSdk "platforms\android-35"
$buildToolsDir = Join-Path $resolvedSdk "build-tools\35.0.0"
$platformToolsDir = Join-Path $resolvedSdk "platform-tools"

if ((-not (Test-Path $platformDir)) -or (-not (Test-Path $buildToolsDir)) -or (-not (Test-Path $platformToolsDir))) {
    Write-Info "Aceitando licencas e instalando platform-tools, android-35 e build-tools;35.0.0..."
    $prevPref = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    1..30 | ForEach-Object { "y" } | & $sdkManagerPath "--sdk_root=$resolvedSdk" --licenses | Out-Null
    & $sdkManagerPath "--sdk_root=$resolvedSdk" "platform-tools" "platforms;android-35" "build-tools;35.0.0"
    $sdkExit = $LASTEXITCODE
    $ErrorActionPreference = $prevPref
    if ($sdkExit -ne 0) {
        throw "sdkmanager falhou com codigo $sdkExit"
    }
    Write-Ok "Componentes Android SDK 35 instalados."
} else {
    Write-Ok "Pacotes Android SDK (platform-tools, android-35, build-tools 35.0.0) ja presentes."
}

# 3. Instalar Gradle 8.10.2 portatil para geracao do Gradle Wrapper
if (-not $gradleBin) {
    Write-Info "Baixando Gradle 8.10.2..."
    $gradleZip = Join-Path $ToolchainDir "gradle-8.10.2-bin.zip"
    $gradleUrl = "https://services.gradle.org/distributions/gradle-8.10.2-bin.zip"
    Download-FileFast $gradleUrl $gradleZip
    Expand-Archive -Path $gradleZip -DestinationPath $ToolchainDir -Force
    Remove-Item $gradleZip -Force
    $gradleBin = Join-Path $ToolchainDir "gradle-8.10.2\bin\gradle.bat"
    Write-Ok "Gradle 8.10.2 instalado em $ToolchainDir\gradle-8.10.2"
}

Write-Ok "Ambiente de desenvolvimento Celpoint pronto!"
