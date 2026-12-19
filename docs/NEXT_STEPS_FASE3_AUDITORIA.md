# Celpoint — Próximos Passos da Auditoria da Fase 3 (Parte 5)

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
- **Parte 4 (`P1-4` e `P1-6` — Presença LAN, Webhook restrito e Hardware H.264/CameraX):**
  - `PresenceEvaluator`: corrigido bypass de `presenceGraceSec` na saída via webhook (`wasPresent` reinicia `lastSeenHomeMs`/`graceStartedAtMs`), remoção da chave de `webhookStates` ao receber `present == false`, boot sem falso `lastSeenHomeMs`, e respeito à carência em saída webhook-only sem dispositivos LAN configurados.
  - `LanPresenceScanner`: normalização de MAC com hífens (`replace('-', ':')`), revalidação de entradas `STALE` em `ip neigh show` via `ipReachabilityProbe` (`InetAddress.isReachable(900)` + fallback `ping -c 1 -W 1`), e injeção de `procArpFile`/`ipReachabilityProbe` para testes JVM.
  - `TokenManager` + `CelpointServer`: criado `SCOPE_PRESENCE_WEBHOOK = "presence:webhook"`, endpoint admin `POST /api/v1/camera/presence/webhook-token` (TTL 365 dias, `Cache-Control: no-store`), suporte em `POST /api/v1/auth/ticket`, e troca da proteção de `POST /api/v1/camera/presence/webhook` para aceitar `SCOPE_PRESENCE_WEBHOOK` (e `SCOPE_ADMIN`), bloqueando demais escopos.
  - `RtspTcpServer`: adicionado `onAccessUnit(nals, ptsUs)` marcando RTP Marker `M=1` exclusivamente no último NAL VCL (`1..5`) da Access Unit; `onNal` delega para `onAccessUnit`.
  - `LiveH264Encoder` + `TimelapseMp4Writer`: seleção pura `chooseBestAvcCodec()` priorizando `isHardwareAccelerated` e `COLOR_FormatYUV420Flexible` via `MediaCodec.getInputImage(inIdx)` (com fallback seguro), `buildAccessUnitAnnexB()` preservando Access Units multi-NAL (ex.: `SEI` + slices) juntas para `MediaMuxer` em `ClipMuxerSession.writeSample()`, e `onAccessUnit` opcional.
  - `AndroidCameraEngine` + `YuvFrameHelper`: cópia em bloco por linha com `.duplicate()` quando `srcW == dstW && srcH == dstH && pixelStride == 1`, `fillMediaImageYuv420()`, `fillRotatedNv21Planes()` (rotação CW `0°/90°/180°/270°` direta em NV21 sem ciclo `Bitmap`), wiring de `onAccessUnit`, e remoção do `Observer<CameraState>` anterior antes de rebind/unbind.
  - **Hardening da rodada Goldfish da Parte 4:** épocas persistidas e separadas (`adminEpoch` / `webhookEpoch` com `.commit()`) + `POST /api/v1/camera/presence/webhook-token/revoke`, resposta mínima `PresenceWebhookResponse` + rate-limit + validação `deviceName` (`1..64`), `ip neigh show` autoritativo sobre `/proc/net/arp` `0x2`, validação estrita de IPv4/MAC + `ProcessBuilder` `ping` fora da shell root, `pollPresence()` desacoplado do loop de bateria, `webhookStates` persistido/case-insensitive/limitado + relógio monotônico + `DISARMED -> AUTO_PRESENCE` com carência, `bufCap` consultado antes de `getInputImage()` para `queueInputBuffer`, bootstrap de `SPS`/`PPS` com `preBufferSec == 0`, fallback HW→SW com `isSizeSupported` + `timelapse` `960×544`, `INFO_OUTPUT_FORMAT_CHANGED`/buffer combinado `CODEC_CONFIG | KEY_FRAME`, drain no EOS do `TimelapseMp4Writer`, `disconnectAllClients()` na rotação RTSP, `paramSets` atômico + filtro `10/11/12` no `RtspTcpServer`, limpeza de `CameraX`/`Observer` em falha de `enc.start()` e shutdown seguro de `analysisExec`.
  - Testes adicionados/expandidos: `SecurityPrimitivesTest`, `PresenceEvaluatorTest`, `LanPresenceScannerTest`, `CelpointServerRoutesTest`, `RtspTcpServerTest`, `H264AndYuvHelperTest`.

---

## Parte 5 — Dashboard Web, Retenção, Tickets e Higiene Release (`P1-3`, `P1-5 Web`, `P2-1`, `P2-2`, `P2-3`)

### 1. Dashboard Web (`web-dashboard/src/pages/CameraSentinelPage.tsx`)
- **Alinhamento da Grade ROI (`P1-3`):** capturar `naturalWidth` / `naturalHeight` no `onLoad` da `<img>` e aplicar `aspectRatio: "${naturalWidth} / ${naturalHeight}"` dinamicamente ao container pai (`max-h-[60vh] mx-auto w-fit`), garantindo alinhamento exato em celulares na vertical (9:16 / 4:3).
- **Acessibilidade da Grade 32×24 (`P2-3`):** implementar *roving `tabIndex`* (`role="grid"`, apenas 1 célula com `tabIndex={0}`, demais `tabIndex={-1}`, navegação por `ArrowUp/Down/Left/Right`).
- **Formulário SMTP (`P1-5 Web`):** trocar `<input type="email">` por `<input type="text">` em **Usuário SMTP** (permite `apikey`, `AKIA...`, SASL) e adicionar checkbox para `smtpStartTls`.
- **Token restrito de presença na UI (`P1-4` UI):** expor botão para gerar/copiar/revogar o token restrito via `POST /api/v1/camera/presence/webhook-token` e `POST /api/v1/camera/presence/webhook-token/revoke` (Tasker / Home Assistant).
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
