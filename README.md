# Celpoint — Hub Doméstico 24/7 para Android

O **Celpoint** transforma um smartphone Android antigo (idealmente com **Root / Custom ROM enxuta**, 3–4 GB RAM, Android 10+) em um **micro-servidor doméstico 24/7** operando na rede local (LAN). O aplicativo funciona mesmo sem Root (apenas o controle de carga da bateria fica indisponível sem Root).

---

## Status do Projeto: Implementado vs. Roadmap

### Implementado (Fases 1, 2 e 3)
1. **Camada Root & Sobrevivência 24/7 (`:core-root`, `:app`):**
   - Trava automática de carregamento da bateria entre **40% e 60%** com prioridade para nós *pass-through* (`charging_enabled`, `battery_charging_enabled`, `mmi_charging_enable` Motorola, `oplus_chg`, `batt_slate_mode` Samsung) e fallback para `input_suspend` / Magisk `acc`.
   - Detecção de queda de energia (Nobreak/UPS) via `sysfs` externo + proteção térmica (`NORMAL`, `THROTTLE`, `CRITICAL` com pausa forçada acima de 46 °C).
   - Serviço persistente Android 15 (`specialUse` + elevação dinâmica para `camera` quando autorizada + WakeLock + WifiLock + `ConnectivityManager.NetworkCallback`) e **Modo Sentinela (Tela Preta)**.
   - Servidor embarcado **Ktor 3.0.3 (Netty)**: porta HTTP `:8080` restrita exclusivamente a `/health` e `/ca.crt` (todo o restante redireciona/exige HTTPS), e porta HTTPS `:8443` com CA Local X.509 restrita (`NameConstraints`) e tickets curtos de 60s por escopo.
2. **Mini-Drive / Cofre Criptografado (`:core-security`, `:feature-vault`, `web-dashboard`):**
   - Criptografia **AES-256-GCM em chunks de 64 KB (`CPV2`)** com seek `O(1)` via `FileChannel` para `HTTP Range`, proteção contra truncamento/adulteração e cota separada (`507 Insufficient Storage`).
   - Explorador Web (`VaultDrivePage`) com drag-and-drop, confirmação de exclusão, visualização segura em `<dialog>`, tranca manual que impede desbloqueio silencioso pelo WebDAV e **Modo Demo** para testes no PC.
   - Servidor **WebDAV (RFC 4918 + cotas RFC 4331)** sobre HTTPS para montar como unidade `Z:\` no Windows Explorer.
3. **Câmera Sentinela & Alertas (`:feature-camera`, `:app`, `CameraSentinelPage`):**
   - Pipeline **CameraX** único (`YUV_420_888`) com detecção adaptativa em 2 estágios: **Estágio 0** em luminância 64×48 com rejeição de mudanças de iluminação + máscara de zonas ignoradas (`16×12`/`32×24`) corrigida por rotação do sensor, e **Estágio 1** opcional via **TensorFlow Lite offline** (`detect.tflite`, pessoa/pet/veículo).
   - Gravação híbrida em **Memória Interna ou Cartão MicroSD** com retenção em 2 camadas (timelapse curto vs eventos longos) e reserva mínima livre: `TimelapseMp4Writer` contínuo + `H264PreBufferRing` em RAM + `ClipMuxerSession` com escrita atômica.
   - **Servidor RTSP embutido (`RtspTcpServer`, RFC 2326 + 6184)** com credencial própria isolada do Cofre, **Auto-Armar/Desarmar por presença na LAN** (`ip neigh`/`isReachable` + carência anti-falso-positivo + webhook), sensores `TYPE_LIGHT` (ganho noturno por exposição, sem flash LED) e acelerômetro (tamper).
   - Alertas multi-canal com foto e cooldown configurável via **Telegram Bot API**, **`ntfy`** e **E-mail SMTP (TLS / STARTTLS)**.

### Roadmap Planejado (Ainda não implementado)
4. **Fase 4 — Hub de Áudio, Voz & Integrações:** `AudioHub` único compartilhado entre detecção sonora YAMNet e Wake-Word offline (`sherpa-onnx`), agente híbrido **Gemini Interactions API v1** com fallback offline + Piper TTS PT-BR, Webhooks, **SMS nativo (`SmsManager`)** e ponte **Google Apps Script** (Drive e Planilhas sem GApps).

### IA Local Opcional na Câmera (`detect.tflite`)
Por padrão, sem modelo extra no aparelho, a câmera opera com o **Estágio 0 adaptativo** (movimento + zonas ROI). Para habilitar classificação local de **pessoa / pet / veículo** sem GApps, copie um modelo TFLite de detecção COCO (ex.: `detect.tflite` ou `efficientdet_lite0.tflite`) via `adb push` para:
`/sdcard/Android/data/com.celpoint.app/files/models/detect.tflite` (ou `/data/user/0/com.celpoint.app/files/models/detect.tflite` com Root).

---

## Guia Completo de Primeiro Uso (Passo a Passo)

### 1. Pré-requisitos no PC Windows
- Instale o **Node.js 20+** manualmente (necessário para compilar o Dashboard Web).
- Verifique ou instale automaticamente JDK 17 portátil, Android SDK 35 (`adb`) e Gradle 8.10.2 em espaço de usuário:
  ```powershell
  powershell -ExecutionPolicy Bypass -File .\scripts\setup-dev-env.ps1 -Install
  ```
  *(Reabra o terminal após a instalação se quiser usar `adb` diretamente pelo `PATH`.)*

### 2. Compilar e Instalar o APK no Celular
```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\build-all.ps1
adb install -r .\android-app\app\build\outputs\apk\debug\app-debug.apk
```
No celular:
1. Abra o **Celpoint** e conceda permissão de **Notificações** e **Root** (no Magisk/KernelSU, se o aparelho tiver Root).
2. Em **Configurações > Bateria** do Android, marque o Celpoint como **Sem restrições** (fora da otimização de bateria / Doze).
3. Reserve um **IP fixo (DHCP estático)** para o celular no seu roteador Wi-Fi (altamente recomendado, pois no Windows `celpoint.local` pode não resolver via mDNS sem Bonjour).

### 3. Confiar no Certificado Local e Fazer o Primeiro Login
1. Na tela do celular, anote o **IP local** e o **SHA-256 CA** exibidos.
2. No navegador do PC, baixe primeiro o certificado raiz em `http://<IP_DO_CELULAR>:8080/ca.crt` e importe em **Autoridades de Certificação Raiz Confiáveis** (ou use `-TrustCa` no script do WebDAV abaixo). *(No Firefox, importe nas configurações de certificados do próprio Firefox.)*
3. Acesse `https://<IP_DO_CELULAR>:8443` e defina sua **senha mestra** (mínimo 8 caracteres). **Guarde essa senha:** ela deriva a chave de criptografia do Mini-Drive e não há recuperação caso seja esquecida.

### 4. Montar o Mini-Drive no Windows Explorer (`Z:\`)
```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\mount-webdav-windows.ps1 -HostAddress <IP_DO_CELULAR> -TrustCa
```
- Quando o Windows pedir credenciais, use usuário **`celpoint`** e sua **senha mestra**.
- **Nota UAC:** se o serviço `WebClient` do Windows estiver parado, inicie-o em um PowerShell **como Administrador** (`Start-Service WebClient`) e execute o script acima em um PowerShell **normal** (se rodar `net use` como Admin, o `Z:\` não aparece no Explorer comum).
- **Limite de 50 MB do Windows:** o WebClient nativo do Windows limita cópias acima de ~50 MB por padrão; para arquivos grandes, use o upload pelo **Painel Web** ou ajuste `FileSizeLimitInBytes` conforme o aviso do script.

---

## Preview Rápido no PC (Modo Demo, sem celular)

```powershell
cd .\web-dashboard
npm install
npm run dev
```
Abra a URL exibida e clique em **"Abrir Modo Demo (Preview Local)"**.

---

## Documentação Adicional

- [Arquitetura Técnica](docs/ARCHITECTURE.md)
- [Template Google Apps Script Bridge (Roadmap Fase 4)](docs/GOOGLE_APPS_SCRIPT_BRIDGE.gs)
