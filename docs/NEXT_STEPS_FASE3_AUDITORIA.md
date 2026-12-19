# Celpoint — Próximos Passos da Auditoria da Fase 3 (Partes 4 e 5)

Este documento consolida o status das correções da auditoria independente da **Fase 3** (Câmera Sentinela, Edge AI, RTSP, Presença LAN e Alertas) para continuidade direta no **Modo Nuvem**.

---

## Já Concluído e Validado

- **Parte 1 (`P0-1`, `P0-2` + correções de concorrência/storage):**
  - `CelpointForegroundService`: `startForeground()` chamado primeiro no `onCreate()` sem I/O na Main Thread; locks separados (`fgsLock` / `serverLifecycleLock`); serialização de shutdown/restart (`pendingShutdownLatches`).
  - `MainActivity`: modo imersivo + `FLAG_KEEP_SCREEN_ON` no blackout; debounce em `notifyServiceCameraReady()`.
  - `BootCompletedReceiver`: `directBootAware="true"` apenas no receiver, com suporte a `LOCKED_BOOT_COMPLETED` (verificando `UserManager.isUserUnlocked`), `BOOT_COMPLETED` e `MY_PACKAGE_REPLACED`.
  - `AndroidCameraController` / `AndroidCameraEngine` / `LiveH264Encoder`: `handleTamper()` resistente a `ENOSPC`; fila de alertas limitada (`urgentAlertQueue` + `alertQueue`); `liveEncoder?.release()` fora de `pipelineLock`; `bindGeneration` em rebind/unbind; `switchStorageRoot()` atômico; `YuvFrameHelper.mapRotatedSourceCoord()` e `fillYuv420PlanesWithStride()`.
  - `CameraMediaRepository`: preservação de arquivo irmão em `deleteMedia()`/`pruneOrphanEventsLocked()`, alinhamento de fronteira `hasRoomForNewRecording()`, quarentena de `events.json` corrompido.
- **Parte 2 (`P0-3` Edge AI):**
  - `TfliteObjectDetector`: mapa COCO 90 classes com as 10 lacunas oficiais (`11, 25, 28, 29, 44, 65, 67, 68, 70, 82`), descoberta dinâmica de layout TF1/TF2 sem limite artificial de 100 detecções, quantização `INT8` segura, `parseLabelLines()` com remoção de BOM `\uFEFF` e preservação de linhas vazias internas, descarte de prefixo `???`/`background`, `labelmap.txt` suportado, validação estrita `64..1024` (sem `coerceIn`), e correção da Regra 3 em `disambiguateVectorOrder()`.
- **Parte 3 (`P1-1`, `P1-2`, `P1-5` backend + rodada Goldfish):**
  - `RtspTcpServer`: estado `playing`/`rtpSeq`/`txLock` por `ClientSession`; `DESCRIBE` não sequestra stream ativo; máquina de estados estrita (`SETUP` exige `Transport: RTP/AVP/TCP` unicast; `PLAY` exige `SETUP` + `Session`); rate-limit por IP (sessões autenticadas imunes a `429` externo); `Semaphore` anti-DoS + deadline total de autenticação (anti-Slowloris) + `keepAlive = true`; `MAX_OUTBOUND_FRAMES = 512`; `SPS`/`PPS` com Marker `M=0` e enfileiramento atômico de `SPS+PPS+IDR`; `resetParameterSets()` e IPv6 no SDP.
  - `AlertDispatcher`: IP fixado na conexão real **HTTP/HTTPS** (`PinnedIpSslSocketFactory` + `Host`) e **SMTP**; bloqueio SSRF de IPv4/IPv6 especiais (`0.0.0.0/8`, `fc00::/7`, `64:ff9b::/96`, `2002::/16`); `validateHostSyntax()`/`validateTargetHost()` sem DNS oculto; leitura SMTP com teto rígido por byte (anti-OOM); `expectCode()` estrito RFC 5321; TLS obrigatório antes de `AUTH LOGIN` no `DefaultSmtpTransport`; `SMTP_EMAIL_REGEX` estrito; headers `Date:`/`Message-ID:` + `quoted-printable` RFC 2045; `sanitizeErrorMessage()` cobrindo `%3A`, `/BOT` e fallback de classe; cooldown atômico em falha parcial e silêncio quando todos os canais estão desabilitados.
  - `AndroidCameraController`: `urgentAlertQueue` priorizada para `TAMPER`/`SYSTEM`, validação sintática fora de `@Synchronized`, `runCatching` em `rtspServer.start()`, `resetParameterSets()` + `disconnectClient()` ao reiniciar vídeo ou entrar em `ThermalLevel.CRITICAL`, captura de SPS/PPS inline em `onNal`, relançamento de `CancellationException`.

---

## Parte 4 — Presença LAN, Webhook Seguro e Mídia Hardware (`P1-4` e `P1-6`)

### 1. `PresenceEvaluator` (`android-app/feature-camera/src/main/kotlin/com/celpoint/feature/camera/PresenceEvaluator.kt`)
- Corrigir bypass de `presenceGraceSec` na saída via Webhook:
  - Atualizar `lastSeenHomeMs = now` enquanto `allHomeMatches.isNotEmpty()` e na transição `present: true -> false` em `onWebhook()`.
  - Remover a chave de `webhookStates` quando `present == false`.
  - Não falsificar `lastSeenHomeMs = now` no boot quando não houver match (usar `graceStartedAtMs = now`).
- Adicionar testes unitários cobrindo: `present = true` -> espera 2h -> `present = false` respeitando integralmente `presenceGraceSec`.

### 2. `LanPresenceScanner` (`android-app/app/src/main/kotlin/com/celpoint/app/camera/LanPresenceScanner.kt`)
- Normalizar MAC com hífens (`replace('-', ':')`) antes de comparar.
- Quando `ip neigh show` retornar entrada `STALE` com o MAC alvo, revalidar sondando `InetAddress.getByName(entry.ip).isReachable(900)` (ou `ping -c 1 -W 1` via `commandExecutor`) antes de declarar ausência.
- Adicionar testes com fake `CommandExecutor` para MAC com hífens e entradas `STALE`.

### 3. Escopo restrito para Webhook de Presença (`CelpointServer.kt` + `TokenManager.kt`)
- Criar token/escopo dedicado (`SCOPE_PRESENCE_WEBHOOK`) para `POST /api/v1/camera/presence/webhook`, deixando de exigir `SCOPE_ADMIN` (24h).
- Expor na UI / API fluxo para gerar/rotacionar o token restrito de presença (Tasker / Home Assistant).

### 4. Hardware H.264 / CameraX (`LiveH264Encoder.kt` + `AndroidCameraEngine.kt`)
- Em `LiveH264Encoder.selectAvcCodec()`:
  - Priorizar `info.isHardwareAccelerated` (`minSdk = 29`).
  - Suportar `COLOR_FormatYUV420Flexible` via `MediaCodec.getInputImage(inIdx)`.
- Preservar Access Units multi-NAL (ex.: `SEI`/`AUD` + slices) juntas para `MediaMuxer` em `ClipMuxerSession.writeSample()`.
- No `RtspTcpServer` / `LiveH264Encoder`: marcar bit RTP Marker `M=1` apenas no último NAL VCL da Access Unit.
- Em `AndroidCameraEngine.bindCameraUseCases()`: guardar referência do `Observer<CameraState>` anterior e removê-lo antes de registrar o novo (elimina vazamento cumulativo a cada rebind).
- Em `YuvFrameHelper`:
  - Usar cópia em bloco por linha (`yBuf.get(out, dstRow, dstW)`) quando `srcW == dstW && yPs == 1`.
  - Rotacionar NV21 diretamente antes de uma única chamada `YuvImage.compressToJpeg` (remove ciclo NV21 -> JPEG -> Bitmap -> Bitmap rotacionado -> JPEG).

---

## Parte 5 — Dashboard Web, Retenção, Tickets e Higiene Release (`P1-3`, `P1-5 Web`, `P2-1`, `P2-2`, `P2-3`)

### 1. Dashboard Web (`web-dashboard/src/pages/CameraSentinelPage.tsx`)
- **Alinhamento da Grade ROI (`P1-3`):** capturar `naturalWidth` / `naturalHeight` no `onLoad` da `<img>` e aplicar `aspectRatio: "${naturalWidth} / ${naturalHeight}"` dinamicamente ao container pai (`max-h-[60vh] mx-auto w-fit`), garantindo alinhamento exato em celulares na vertical (9:16 / 4:3).
- **Acessibilidade da Grade 32×24 (`P2-3`):** implementar *roving `tabIndex`* (`role="grid"`, apenas 1 célula com `tabIndex={0}`, demais `tabIndex={-1}`, navegação por `ArrowUp/Down/Left/Right`).
- **Formulário SMTP (`P1-5 Web`):** trocar `<input type="email">` por `<input type="text">` em **Usuário SMTP** (permite `apikey`, `AKIA...`, SASL) e adicionar checkbox para `smtpStartTls`.
- **Download de mídia (`P2-2`):** gerar novo ticket escopado ao clicar em **"Baixar"** no modal `<video>`.
- **Testes Vitest (`CameraSentinel.test.tsx`):** cobrir proporção retrato (`720×1280`), submissão de `smtpUser = "apikey"` e navegação por teclado na grade ROI.

### 2. Backend — Retenção, `.tmp` e Tickets (`CameraMediaRepository.kt`, `TokenManager.kt`, `CelpointServer.kt`)
- **`P2-1` Retenção Camada 2:** em `CameraMediaRepository.enforceRetention()`, purgar primeiro segmentos `timelapse` mais antigos antes de remover `clips` e `snapshots` de eventos.
- **`P2-2` Bloqueio `.tmp`:** rejeitar `clean.endsWith(".tmp")` em `CameraMediaRepository.validateFilename()`.
- **`P2-2` TTL de vídeo:** elevar TTL apenas para escopos `camera:(clip|timelapse)/...` (ex.: `600s`–`900s`).
- **`P2-2` Escopo exato em `?ticket=`:** adicionar `TokenManager.verifyExactScope(ticket, requiredScope)` exigindo `claims.scope == requiredScope` (não aceitar `SCOPE_ADMIN` via query string).

### 3. Build Release APK (`android-app/app/build.gradle.kts` + `proguard-rules.pro`)
- **`P2-3` Tamanho do APK:** configurar `ndk.abiFilters += listOf("arm64-v8a", "armeabi-v7a")` (ou `splits { abi { ... } }`) para remover ~9 MB de `libtensorflowlite_jni.so` x86/x86_64 em builds ARM.
- Restringir regras ProGuard de `io.netty.**` e `org.bouncycastle.**` apenas às classes efetivamente refletidas (`Atomic*FieldUpdater`, `ChannelHandler`, provedores JCA usados).

### 4. Validação Final (Parte 5)
- Executar `scripts/build-all.ps1` completo (Vitest + Build Web + Sync + Testes Android + APK) e validar Build Release R8 (`assembleRelease`).

---

## Validação Obrigatória em Dispositivo Físico Android (10–15)

1. **Android 14/15 (`targetSdk = 35`):** conceder `CAMERA` na `MainActivity`, bloquear a tela física e acionar `POST /api/v1/camera/start` pela LAN; testar `adb reboot` com `CameraConfig.enabled = true` (com e sem Root) e 30+ min em Doze.
2. **Hardware `MediaCodec` / `MediaMuxer`:** validar `selectAvcCodec()`, `KEY_STRIDE`/`KEY_SLICE_HEIGHT` e UV/VU em `720p`, `1080p` e `540p`; decodificação em VLC / `ffplay -rtsp_transport tcp` / Chrome e Safari (`<video>` Range 206); transições `THROTTLE` e `CRITICAL`.
3. **MicroSD e Queda de Energia (Soak 24h–72h):** alternância `internal` <-> `removable` durante gravação ativa, remoção do MicroSD confirmando continuidade dos alertas em RAM, `dumpsys meminfo` e integridade de `.mp4` após corte de alimentação.
