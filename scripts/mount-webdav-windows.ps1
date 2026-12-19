[CmdletBinding()]
param(
    [Parameter(HelpMessage = "IP local do celular (ex: 192.168.1.55). Evite depender de celpoint.local no Windows.")]
    [string]$HostAddress = "",
    [int]$HttpsPort = 8443,
    [int]$HttpPort = 8080,
    [string]$DriveLetter = "Z",
    [string]$Username = "celpoint",
    [string]$ExpectedThumbprint = "",
    [switch]$TrustCa,
    [switch]$Unmount
)

$ErrorActionPreference = "Stop"
$ProgressPreference = "SilentlyContinue"
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12 -bor [Net.SecurityProtocolType]::Tls13

$drive = "${DriveLetter}:"

if ($Unmount) {
    Write-Host "[Celpoint WebDAV] Desmontando unidade $drive..." -ForegroundColor Cyan
    & net use $drive /delete /y
    exit $LASTEXITCODE
}

if ([string]::IsNullOrWhiteSpace($HostAddress)) {
    $HostAddress = Read-Host "Digite o IP local do celular (exibido na tela do app Celpoint, ex: 192.168.1.55)"
}
if ([string]::IsNullOrWhiteSpace($HostAddress)) {
    throw "Endereco IP/host do celular e obrigatorio."
}

$davUnc = "https://${HostAddress}:${HttpsPort}/dav"

# 1. Baixar e verificar fingerprint SHA-256 antes de confiar na CA local
if ($TrustCa) {
    $caUrl = "http://${HostAddress}:${HttpPort}/ca.crt"
    $tmpCert = Join-Path $env:TEMP ("celpoint-ca-" + [guid]::NewGuid().ToString("N") + ".crt")
    Write-Host "[Celpoint WebDAV] Baixando CA local de $caUrl..." -ForegroundColor Cyan
    try {
        Invoke-WebRequest -Uri $caUrl -OutFile $tmpCert -UseBasicParsing
        $certObj = New-Object System.Security.Cryptography.X509Certificates.X509Certificate2($tmpCert)
        $sha256 = [System.Security.Cryptography.SHA256]::Create()
        $hashBytes = $sha256.ComputeHash($certObj.RawData)
        $actualFingerprint = ($hashBytes | ForEach-Object { $_.ToString("X2") }) -join ":"

        Write-Host "Fingerprint SHA-256 da CA recebida: $actualFingerprint" -ForegroundColor Yellow

        if (-not [string]::IsNullOrWhiteSpace($ExpectedThumbprint)) {
            $normExpected = ($ExpectedThumbprint -replace "[^0-9A-Fa-f]", "").ToUpperInvariant()
            $normActual = ($actualFingerprint -replace "[^0-9A-Fa-f]", "").ToUpperInvariant()
            if ($normExpected -ne $normActual) {
                throw "ALERTA DE SEGURANCA: Fingerprint da CA nao confere! Esperado=$normExpected, Recebido=$normActual"
            }
        } else {
            Write-Host "Confira se este SHA-256 e identico ao exibido na tela do app Celpoint no celular." -ForegroundColor Gray
            $confirm = Read-Host "Deseja confiar nesta CA no Windows? (digite S para confirmar)"
            if ($confirm -notin @("S", "s", "Y", "y")) {
                throw "Importacao da CA cancelada pelo usuario."
            }
        }

        Write-Host "Nota: o Windows exibira um aviso de seguranca do sistema — clique em 'Sim' para concluir." -ForegroundColor Gray
        Import-Certificate -FilePath $tmpCert -CertStoreLocation "Cert:\CurrentUser\Root" | Out-Null
        Write-Host "[OK] Certificado CA importado em Cert:\CurrentUser\Root (Firefox usa loja propria)." -ForegroundColor Green
    } finally {
        Remove-Item $tmpCert -Force -ErrorAction SilentlyContinue
    }
}

# 2. Verificar servico WebClient do Windows (com aviso sobre UAC split-token)
$webClient = Get-Service -Name "WebClient" -ErrorAction SilentlyContinue
if (-not $webClient) {
    Write-Warning "Servico WebClient nao encontrado. Em algumas versoes do Windows Server e necessario ativar 'WebDAV Redirector'."
} elseif ($webClient.Status -ne "Running") {
    Write-Host "[Celpoint WebDAV] Servico WebClient esta parado. Tentando iniciar..." -ForegroundColor Yellow
    try {
        Start-Service -Name "WebClient"
        Write-Host "[OK] Servico WebClient iniciado." -ForegroundColor Green
    } catch {
        Write-Warning "Nao foi possivel iniciar o servico WebClient sem elevacao."
        Write-Host "IMPORTANTE (UAC): abra um PowerShell como Administrador apenas para rodar 'Start-Service WebClient', e depois execute este script em um PowerShell NORMAL (sem Admin) para a unidade $drive aparecer no Windows Explorer." -ForegroundColor Yellow
    }
}

# 3. Verificar limite padrao de 50 MB do Windows WebClient (somente leitura)
$regPath = "HKLM:\SYSTEM\CurrentControlSet\Services\WebClient\Parameters"
if (Test-Path $regPath) {
    $props = Get-ItemProperty -Path $regPath -Name "FileSizeLimitInBytes" -ErrorAction SilentlyContinue
    if ($props -and $props.FileSizeLimitInBytes -le 52428800) {
        Write-Warning "O Windows WebClient esta com limite padrao de ~50 MB por arquivo (erro 0x800700DF em arquivos maiores)."
        Write-Host "Para arquivos > 50 MB, envie pelo Painel Web ou execute como Administrador:" -ForegroundColor Yellow
        Write-Host "  Set-ItemProperty -Path '$regPath' -Name 'FileSizeLimitInBytes' -Value 4294967295; Restart-Service WebClient" -ForegroundColor Gray
    }
}

# 4. Mapear unidade de rede
Write-Host "[Celpoint WebDAV] Mapeando $drive -> $davUnc (usuario: $Username)..." -ForegroundColor Cyan
Write-Host "Quando solicitado, digite sua senha mestra do Celpoint." -ForegroundColor Gray
& net use $drive $davUnc "/user:$Username" /persistent:yes
if ($LASTEXITCODE -eq 0) {
    Write-Host "[OK] Unidade $drive montada com sucesso!" -ForegroundColor Green
} else {
    Write-Warning "Falha ao montar $drive (codigo $LASTEXITCODE). Confirme se o cofre esta desbloqueado no Painel Web, se a CA foi confiada (-TrustCa) e se o IP $HostAddress esta correto."
    exit $LASTEXITCODE
}
