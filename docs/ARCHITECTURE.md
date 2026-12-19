# Arquitetura Técnica — Celpoint

## Visão Geral do Sistema

O Celpoint é organizado como um monorepo modular separando o aplicativo Android (`android-app/`) do painel web embarcado (`web-dashboard/`), compilado em bundle estático e empacotado dentro do APK em `assets/web/`.

* **Implementado atualmente:** Fases 1, 2 e 3 (`:core-common`, `:core-root`, `:core-security`, `:feature-vault`, `:feature-camera`, `:feature-server`, `:app` e `web-dashboard`).
* **Roadmap futuro:** Fase 4 (AudioHub, Voz, SMS & Google Apps Script).

```mermaid
flowchart TB
    subgraph HW["Hardware e Root (Android)"]
        PWR["Root Sysfs / ACC (Carga 40-60% + Termico)"]
        STG["Armazenamento (/files/vault + /camera ou MicroSD)"]
        CAM["CameraX YUV + MediaCodec H.264 + Sensores (Ativo)"]
        MIC["[Fase 4] AudioRecord Unico (16kHz PCM)"]
    end

    subgraph CORE["Celpoint Core (ForegroundService specialUse|camera 24/7)"]
        subgraph VAULT["Mini-Drive / Cofre (Fase 2 — Ativo)"]
            CRYPTO["AES-256-GCM em Chunks 64KB (CPV2)"]
            V_REPO["VaultRepository (Staging + Cota + Reserva 512MB)"]
            DAV["WebDavHandler (RFC 4918 + Cotas RFC 4331)"]
        end

        subgraph CAMERA["Camera Sentinela (Fase 3 — Ativo)"]
            STAGE0["Estagio 0: Motion 64x48 Y-Plane + ROI Mask"]
            STAGE1["Estagio 1: TFLite Local (detect.tflite opcional)"]
            MUX["H264PreBufferRing + ClipMuxer + TimelapseMp4"]
            RTSP["RtspTcpServer (credencial propria) + Alertas"]
        end

        subgraph SRV["Servidor Embarcado (Ktor Netty — Ativo)"]
            HTTP_GATE["HTTP :8080 (Apenas /health e /ca.crt)"]
            TLS["HTTPS :8443 (CA Local NameConstraints + NetworkCallback)"]
            AUTH["MasterAuthCoordinator (Rate-Limit + Fast Cache WebDAV)"]
            API["REST API + Tickets 60s + WebSocket + Dashboard React"]
        end

        subgraph FUTURE["Fase 4 (Roadmap Planejado)"]
            AUDIO["AudioHub + YAMNet + Sherpa-ONNX + Gemini + GAS/SMS"]
        end
    end

    PWR --> API
    CAM --> STAGE0 --> STAGE1 --> MUX --> RTSP
    STG <--> CRYPTO <--> V_REPO
    STG <--> MUX
    V_REPO <--> API
    V_REPO <--> DAV
    MUX <--> API
    AUTH --- API & DAV
    HTTP_GATE -.->|/ca.crt| TLS
    TLS --- API & DAV
```

---

## Decisões de Engenharia e Segurança (Implementadas)

### 1. Port Gate HTTP vs. HTTPS e CA Local Restrita (`:core-security`, `:feature-server`)
- A porta HTTP `:8080` possui um interceptor estrito (`httpPortForGate`): aceita **apenas** `GET /health` e `GET /ca.crt`. Qualquer `GET` em outra rota recebe `301` para HTTPS (`:8443`), e métodos de escrita/API/WebDAV recebem `426 Upgrade Required`.
- O `LocalCaGenerator` gera uma CA local X.509 com **`NameConstraints` crítico** restringindo a CA apenas a `celpoint.local`, `localhost` e faixas IPv4 privadas/loopback (`127.0.0.0/8`, `10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`), além de calcular e exibir o **fingerprint SHA-256** na tela do celular.
- Um `ConnectivityManager.NetworkCallback` monitora mudanças de IP na interface Wi-Fi/Ethernet e re-emite automaticamente o certificado do servidor sob a mesma CA já confiada.

### 2. Autenticação, Tickets de 60s e Cache Rápido WebDAV (`MasterAuthCoordinator`, `TokenManager`)
- **Proteção contra força bruta e CPU DoS:** tentativas de login/WebDAV são limitadas por IP (5 falhas em 60s bloqueiam por 30s). Após validar uma vez via PBKDF2-HMAC-SHA256 (310.000 iterações), o WebDAV usa um cache em memória com chave efêmera HMAC (`O(1)`), evitando travar a CPU com 310k iterações a cada requisição do Windows Explorer.
- **Tranca manual respeitada:** ao clicar em *Trancar Cofre*, `manuallyLocked = true` limpa a chave da RAM e faz o WebDAV responder `423 Locked` em vez de destrancar silenciosamente em segundo plano.
- **Tickets curtos por escopo:** previews e WebSocket usam tickets de 60 segundos vinculados exatamente ao escopo (`file:<caminho>` ou `ws`), nunca expondo o token admin de 24h em URLs.

### 3. Cofre em Chunks `CPV2` e WebDAV Windows (`:feature-vault`)
- Arquivos são cifrados em blocos de 64 KB (`AES-256-GCM`) com nonce derivado (`baseIv XOR chunkIndex`) e AAD autenticando tamanho de bloco, índice e flag final, permitindo seek `O(1)` via `FileChannel` para `HTTP Range`.
- Uploads passam por `.staging/` com teto `maxPlaintextBytes` em tempo real (preservando cota e reserva mínima de 512 MB livre em `/data`), verificação de truncamento (`Content-Length`) e rollback seguro em substituições.
- `VaultHttpResponder` envia `X-Content-Type-Options: nosniff`, `Content-Security-Policy: default-src 'none'; sandbox;` e força `Content-Disposition: attachment` para conteúdo ativo (`.html`, `.svg`, `.xml`, `.js`).

### 4. Bateria e Sobrevivência 24/7 (`:core-root`, `:app`)
- `SysfsBatteryDriver` prioriza nós *pass-through* (`charging_enabled`, `battery_charging_enabled`, `mmi_charging_enable`, `oplus_chg`, `batt_slate_mode`) antes de `input_suspend`, e lê presença externa de energia (`usb/online`, `usb/present`, `ac/online`) para detectar quedas de energia mesmo durante `PAUSED_BY_POLICY`.
- Na inicialização (`reconcileOnStartup`), o serviço garante que o kernel não ficou travado com carga desligada após uma queda anterior; em `ThermalLevel.CRITICAL` (`>= 46 °C`), pausa o carregamento automaticamente.
- A avaliação de bateria/root roda em `Dispatchers.IO` via `Channel(CONFLATED)` (nunca na Main Thread), e o `CelpointForegroundService` usa `foregroundServiceType="specialUse"` com `onTimeout()` tratado.

### 5. Câmera Sentinela, Pré-Buffer H.264 e Presença (`:feature-camera`, `:app`)
- **Pipeline único sem `RootEncoder`:** usa `CameraX` (`ImageAnalysis YUV_420_888`) compartilhada entre detecção de movimento em 64×48 com cancelamento de luz global + máscara ROI corrigida por rotação, `TfliteObjectDetector` opcional em Estágio 1, `TimelapseMp4Writer`, `H264PreBufferRing` em RAM e `RtspTcpServer` RFC 2326/6184 embutido com senha própria isolada.
- **Android 14/15 `foregroundServiceType`:** inicia sempre em `SPECIAL_USE` e só promove dinamicamente para `SPECIAL_USE or CAMERA` após a permissão `CAMERA` ser concedida.
- **Proteção física e térmica:** `SensorGuard` detecta tamper no acelerômetro (ignorando cooldown) e baixa luminosidade (`TYPE_LIGHT` com ganho por exposição, nunca LED flash); `ThermalLevel.CRITICAL` suspende gravações via `RecordingStateMachine`.

---

## Notas Arquiteturais para a Fase 4 (Roadmap)
- **Microfone Único (`AudioHub`):** instância única de `AudioRecord` (16 kHz PCM) com `BufferOverflow.DROP_OLDEST` para YAMNet e `sherpa-onnx` sem conflito de hardware.
- **Custom ROM sem GApps:** fallback para **Piper TTS (PT-BR offline via `sherpa-onnx`)**, **Google Apps Script Bridge** (`docs/GOOGLE_APPS_SCRIPT_BRIDGE.gs` — evoluindo para *resumable uploads* no Drive para clipes HD) e **SMS nativo (`SmsManager`)** como contingência offline.
