import {
  AlertChannelConfigPayload,
  AlertChannelConfigPublic,
  AlertTestResult,
  AuthStatusResponse,
  CameraArmMode,
  CameraConfig,
  CameraEventRecord,
  CameraMediaItem,
  CameraStatusSnapshot,
  CelpointClient,
  ChargePolicyConfig,
  LogEntry,
  RootStatus,
  RtspCredentialsResponse,
  SystemTelemetrySnapshot,
  TelemetrySubscription,
  VaultItemDto,
  VaultListResponse,
  VaultStatusDto,
  validateChargePolicy
} from "./celpointClient";

export class DemoCelpointClient implements CelpointClient {
  readonly isDemo = true;

  private policy: ChargePolicyConfig = { enabled: true, minPercent: 40, maxPercent: 60 };
  private batteryPercent = 54;
  private paused = true;
  private uptime = 3420;
  private logs: LogEntry[] = [
    {
      timestampMs: Date.now() - 120_000,
      level: "INFO",
      tag: "Boot",
      message: "Celpoint Demo inicializado com driver sysfs simulado."
    },
    {
      timestampMs: Date.now() - 60_000,
      level: "INFO",
      tag: "Bateria",
      message: "Carregamento pausado via charging_enabled em 60%."
    },
    {
      timestampMs: Date.now() - 15_000,
      level: "INFO",
      tag: "TLS",
      message: "CA Local e certificado TLS prontos para o IP da LAN."
    }
  ];

  async getAuthStatus(): Promise<AuthStatusResponse> {
    return { initialized: true, authenticated: true };
  }

  async setupPassword(): Promise<string> {
    return "demo-token";
  }

  async login(): Promise<string> {
    return "demo-token";
  }

  async logout(): Promise<void> {
    // No-op in demo
  }

  async createTicket(_token: string, scope: string): Promise<string> {
    return `demo-ticket-${scope}`;
  }

  async getTelemetry(): Promise<SystemTelemetrySnapshot> {
    return this.buildSnapshot();
  }

  async updateChargePolicy(_token: string, policy: ChargePolicyConfig): Promise<ChargePolicyConfig> {
    const err = validateChargePolicy(policy);
    if (err) throw new Error(err);
    this.policy = { ...policy };
    this.logs.unshift({
      timestampMs: Date.now(),
      level: "INFO",
      tag: "Bateria",
      message: `Política salva: ${policy.enabled ? `${policy.minPercent}%–${policy.maxPercent}%` : "desativada"}`
    });
    return this.policy;
  }

  async probeRoot(): Promise<RootStatus> {
    this.logs.unshift({
      timestampMs: Date.now(),
      level: "INFO",
      tag: "Root",
      message: "Sondagem concluída: nó charging_enabled ativo."
    });
    return {
      rootAvailable: true,
      detectedDriver: "charging_enabled",
      probedNodes: ["/sys/class/power_supply/battery/charging_enabled", "acc (Magisk CLI)"]
    };
  }

  async getLogs(_token: string, limit = 100): Promise<LogEntry[]> {
    return this.logs.slice(0, limit);
  }

  subscribeTelemetry(
    _token: string,
    onTelemetry: (snap: SystemTelemetrySnapshot) => void,
    onLog: (entry: LogEntry) => void
  ): TelemetrySubscription {
    const id = window.setInterval(() => {
      this.uptime += 2;
      if (this.policy.enabled) {
        if (this.paused) {
          this.batteryPercent = Math.max(this.policy.minPercent, this.batteryPercent - 1);
          if (this.batteryPercent <= this.policy.minPercent) {
            this.paused = false;
            const entry: LogEntry = {
              timestampMs: Date.now(),
              level: "INFO",
              tag: "Bateria",
              message: `Carregamento retomado em ${this.batteryPercent}% (simulado).`
            };
            this.logs.unshift(entry);
            onLog(entry);
          }
        } else {
          this.batteryPercent = Math.min(this.policy.maxPercent, this.batteryPercent + 1);
          if (this.batteryPercent >= this.policy.maxPercent) {
            this.paused = true;
            const entry: LogEntry = {
              timestampMs: Date.now(),
              level: "INFO",
              tag: "Bateria",
              message: `Carregamento pausado em ${this.batteryPercent}% (simulado).`
            };
            this.logs.unshift(entry);
            onLog(entry);
          }
        }
      }
      onTelemetry(this.buildSnapshot());
    }, 2000);

    return {
      close: () => window.clearInterval(id)
    };
  }

  getCaCertUrl(): string {
    return "#demo-ca";
  }

  // --- Camera Sentinela (Demo Fase 3) ---
  private demoCameraConfig: CameraConfig = {
    enabled: true,
    armMode: "AUTO_PRESENCE",
    resolution: "720p",
    cameraLens: "back",
    timelapseIntervalSec: 5,
    clipLingerSec: 15,
    preBufferSec: 6,
    motionSensitivity: 6,
    motionMaskSpec: "g16x12:000000000000000000000000000000000000000000000000",
    edgeAiEnabled: true,
    edgeAiLabels: ["person", "pet", "vehicle"],
    edgeAiMinConfidence: 0.45,
    rtspEnabled: false,
    rtspPort: 8554,
    storageMode: "removable",
    storageCapBytes: 8 * 1024 ** 3,
    timelapseRetentionDays: 3,
    eventRetentionDays: 14,
    nightExposureBoost: true,
    tamperSensitivityG: 1.8,
    lowLightLuxThreshold: 10,
    presenceDevices: [{ name: "Celular Principal", ipOrMac: "192.168.1.22", enabled: true }],
    presenceGraceSec: 300,
    alertCooldownSec: 60
  };
  private demoCameraActive = true;
  private demoRtspPass = "demoRtsp92kQ";
  private demoAlertConfig: AlertChannelConfigPayload = {
    telegramEnabled: false,
    telegramBotToken: "",
    telegramChatId: "",
    ntfyEnabled: true,
    ntfyServerUrl: "https://ntfy.sh",
    ntfyTopic: "celpoint-demo-casa",
    ntfyToken: "",
    smtpEnabled: false,
    smtpHost: "",
    smtpPort: 587,
    smtpUser: "",
    smtpPassword: "",
    smtpTo: "",
    smtpStartTls: true
  };
  private demoEvents: CameraEventRecord[] = [
    {
      id: "ev-demo-1",
      timestampMs: Date.now() - 420_000,
      type: "PERSON",
      confidence: 0.87,
      detectedLabels: ["person"],
      clipFilename: "clip_demo_person.mp4",
      snapshotFilename: "snap_demo_person.jpg",
      durationSec: 18,
      sizeBytes: 3_420_000,
      summary: "Detectado: person (87%)"
    },
    {
      id: "ev-demo-2",
      timestampMs: Date.now() - 1_800_000,
      type: "MOTION",
      confidence: 0,
      detectedLabels: [],
      clipFilename: "clip_demo_motion.mp4",
      snapshotFilename: "snap_demo_motion.jpg",
      durationSec: 12,
      sizeBytes: 2_110_000,
      summary: "Movimento detectado na cena"
    }
  ];
  private demoMedia: CameraMediaItem[] = [
    {
      filename: "clip_demo_person.mp4",
      kind: "clip",
      sizeBytes: 3_420_000,
      lastModifiedMs: Date.now() - 420_000,
      mimeType: "video/mp4"
    },
    {
      filename: "clip_demo_motion.mp4",
      kind: "clip",
      sizeBytes: 2_110_000,
      lastModifiedMs: Date.now() - 1_800_000,
      mimeType: "video/mp4"
    },
    {
      filename: "tl_demo_hoje.mp4",
      kind: "timelapse",
      sizeBytes: 18_450_000,
      lastModifiedMs: Date.now() - 900_000,
      mimeType: "video/mp4"
    }
  ];

  private buildDemoCameraStatus(): CameraStatusSnapshot {
    const armed = this.demoCameraConfig.armMode !== "DISARMED";
    const rtspRunning = this.demoCameraActive && this.demoCameraConfig.rtspEnabled;
    return {
      cameraPermissionGranted: true,
      active: this.demoCameraActive,
      recordingState: !this.demoCameraActive || !armed ? "STOPPED" : "TIMELAPSE",
      armed,
      armReason:
        this.demoCameraConfig.armMode === "ARMED"
          ? "Armada manualmente"
          : this.demoCameraConfig.armMode === "DISARMED"
          ? "Desarmada manualmente"
          : "Armada automaticamente (ninguém na rede)",
      rtspRunning,
      rtspUrl: rtspRunning
        ? `rtsp://celpoint@192.168.1.55:${this.demoCameraConfig.rtspPort}/live`
        : null,
      rtspClientConnected: false,
      rtspUsername: "celpoint",
      rtspHasPassword: true,
      activeStoragePath:
        this.demoCameraConfig.storageMode === "removable"
          ? "/storage/6A3F-1B02/Android/data/com.celpoint.app/files/camera"
          : "/data/user/0/com.celpoint.app/files/camera",
      removableStorageAvailable: true,
      storageUsedBytes: this.demoMedia.reduce((acc, m) => acc + m.sizeBytes, 0),
      storageCapBytes: this.demoCameraConfig.storageCapBytes,
      storageFreeBytes: 112 * 1024 ** 3,
      clipCount: this.demoMedia.filter((m) => m.kind === "clip").length,
      timelapseCount: this.demoMedia.filter((m) => m.kind === "timelapse").length,
      edgeAiBackend: "TFLite (detect.tflite, 300x300 — demo)",
      edgeAiModelLoaded: true,
      lastError: null,
      presence: {
        mode: this.demoCameraConfig.armMode,
        armed,
        homeDetected: false,
        matchedDevices: [],
        lastSeenHomeMs: Date.now() - 3_600_000,
        reason:
          this.demoCameraConfig.armMode === "DISARMED"
            ? "Desarmada manualmente"
            : "Armada automaticamente (simulado)"
      },
      sensors: {
        ambientLux: 18.4,
        lowLightActive: false,
        tamperTriggeredAtMs: null,
        accelDeltaG: 0.02
      },
      lastEvent: this.demoEvents[0] ?? null
    };
  }

  async getCameraStatus(): Promise<CameraStatusSnapshot> {
    return this.buildDemoCameraStatus();
  }

  async getCameraConfig(): Promise<CameraConfig> {
    return { ...this.demoCameraConfig };
  }

  async updateCameraConfig(_token: string, config: CameraConfig): Promise<CameraConfig> {
    this.demoCameraConfig = { ...config };
    return this.getCameraConfig();
  }

  async updateCameraMask(_token: string, motionMaskSpec: string): Promise<CameraConfig> {
    this.demoCameraConfig = { ...this.demoCameraConfig, motionMaskSpec };
    return this.getCameraConfig();
  }

  async updateCameraArm(_token: string, armMode: CameraArmMode): Promise<CameraStatusSnapshot> {
    this.demoCameraConfig = { ...this.demoCameraConfig, armMode };
    return this.buildDemoCameraStatus();
  }

  async startCamera(): Promise<CameraStatusSnapshot> {
    this.demoCameraActive = true;
    this.demoCameraConfig = { ...this.demoCameraConfig, enabled: true };
    return this.buildDemoCameraStatus();
  }

  async stopCamera(): Promise<CameraStatusSnapshot> {
    this.demoCameraActive = false;
    this.demoCameraConfig = { ...this.demoCameraConfig, enabled: false };
    return this.buildDemoCameraStatus();
  }

  async getRtspCredentials(): Promise<RtspCredentialsResponse> {
    return {
      username: "celpoint",
      password: this.demoRtspPass,
      rtspUrl: `rtsp://celpoint:${this.demoRtspPass}@192.168.1.55:${this.demoCameraConfig.rtspPort}/live`
    };
  }

  async rotateRtspPassword(): Promise<RtspCredentialsResponse> {
    this.demoRtspPass = `rtspDemo${Math.floor(1000 + Math.random() * 9000)}`;
    return {
      username: "celpoint",
      password: this.demoRtspPass,
      rtspUrl: `rtsp://celpoint:${this.demoRtspPass}@192.168.1.55:${this.demoCameraConfig.rtspPort}/live`
    };
  }

  async createPresenceWebhookToken(): Promise<{ ticket: string; expiresInSeconds: number }> {
    return {
      ticket: `demo.webhook.${Math.floor(1000 + Math.random() * 9000)}`,
      expiresInSeconds: 365 * 86_400
    };
  }

  async revokePresenceWebhookTokens(): Promise<void> {
    // No-op in demo mode
  }

  getCameraSnapshotUrlWithTicket(): string {
    const svg = encodeURIComponent(
      `<svg xmlns="http://www.w3.org/2000/svg" width="640" height="360" viewBox="0 0 640 360">` +
        `<defs><linearGradient id="g" x1="0" y1="0" x2="1" y2="1"><stop offset="0%" stop-color="#0f172a"/><stop offset="100%" stop-color="#1e293b"/></linearGradient></defs>` +
        `<rect width="640" height="360" fill="url(#g)"/>` +
        `<rect x="18" y="18" width="604" height="324" fill="none" stroke="#38bdf8" stroke-opacity="0.35" stroke-dasharray="8 6"/>` +
        `<text x="32" y="48" fill="#38bdf8" font-family="monospace" font-size="16">CELPOINT SENTINELA [DEMO] • ${new Date().toLocaleTimeString()}</text>` +
        `<text x="32" y="80" fill="#94a3b8" font-family="sans-serif" font-size="14">Pinte células nesta imagem para ignorar árvores, rua ou cortinas</text>` +
        `</svg>`
    );
    return `data:image/svg+xml;charset=utf-8,${svg}`;
  }

  async listCameraEvents(_token: string, limit = 100): Promise<CameraEventRecord[]> {
    return this.demoEvents.slice(0, limit);
  }

  async listCameraMedia(_token: string, kind?: string): Promise<CameraMediaItem[]> {
    if (!kind) return [...this.demoMedia];
    return this.demoMedia.filter((m) => m.kind === kind);
  }

  getCameraMediaUrlWithTicket(_ticket: string, kind: string): string {
    if (kind === "snapshot") {
      return this.getCameraSnapshotUrlWithTicket();
    }
    return "#demo-video";
  }

  async deleteCameraMedia(_token: string, kind: string, filename: string): Promise<void> {
    this.demoMedia = this.demoMedia.filter((m) => !(m.kind === kind && m.filename === filename));
    this.demoEvents = this.demoEvents.filter(
      (e) =>
        !(
          (kind === "clip" && e.clipFilename === filename) ||
          (kind === "snapshot" && e.snapshotFilename === filename)
        )
    );
  }

  async getAlertConfig(): Promise<AlertChannelConfigPublic> {
    return {
      telegramEnabled: this.demoAlertConfig.telegramEnabled,
      hasTelegramBotToken: Boolean(this.demoAlertConfig.telegramBotToken),
      telegramChatId: this.demoAlertConfig.telegramChatId,
      ntfyEnabled: this.demoAlertConfig.ntfyEnabled,
      ntfyServerUrl: this.demoAlertConfig.ntfyServerUrl,
      ntfyTopic: this.demoAlertConfig.ntfyTopic,
      hasNtfyToken: Boolean(this.demoAlertConfig.ntfyToken),
      smtpEnabled: this.demoAlertConfig.smtpEnabled,
      smtpHost: this.demoAlertConfig.smtpHost,
      smtpPort: this.demoAlertConfig.smtpPort,
      smtpUser: this.demoAlertConfig.smtpUser,
      hasSmtpPassword: Boolean(this.demoAlertConfig.smtpPassword),
      smtpTo: this.demoAlertConfig.smtpTo,
      smtpStartTls: this.demoAlertConfig.smtpStartTls
    };
  }

  async updateAlertConfig(
    _token: string,
    config: AlertChannelConfigPayload
  ): Promise<AlertChannelConfigPublic> {
    this.demoAlertConfig = {
      ...config,
      telegramBotToken: config.telegramBotToken || this.demoAlertConfig.telegramBotToken,
      ntfyToken: config.ntfyToken || this.demoAlertConfig.ntfyToken,
      smtpPassword: config.smtpPassword || this.demoAlertConfig.smtpPassword
    };
    return this.getAlertConfig();
  }

  async testAlert(_token: string, channel = "all"): Promise<AlertTestResult> {
    return {
      ok: true,
      channelResults: { [channel]: "ok (simulado no Modo Demo)" }
    };
  }

  private vaultUnlocked = true;
  private vaultQuotaBytes = 10 * 1024 ** 3;
  private vaultBytesIn = 248_900;
  private vaultBytesOut = 64_120;
  private demoVault = new Map<string, { item: VaultItemDto; text?: string; url?: string }>([
    [
      "Documentos",
      {
        item: {
          name: "Documentos",
          path: "Documentos",
          isDirectory: true,
          sizeBytes: 0,
          lastModifiedMs: Date.now() - 86_400_000,
          mimeType: "inode/directory",
          etag: '"dir-docs"'
        }
      }
    ],
    [
      "Backups",
      {
        item: {
          name: "Backups",
          path: "Backups",
          isDirectory: true,
          sizeBytes: 0,
          lastModifiedMs: Date.now() - 43_200_000,
          mimeType: "inode/directory",
          etag: '"dir-backups"'
        }
      }
    ],
    [
      "README-Cofre.txt",
      {
        item: {
          name: "README-Cofre.txt",
          path: "README-Cofre.txt",
          isDirectory: false,
          sizeBytes: 184,
          lastModifiedMs: Date.now() - 3_600_000,
          mimeType: "text/plain; charset=utf-8",
          etag: '"readme-1"'
        },
        text:
          "Celpoint Mini-Drive Criptografado (AES-256-GCM 64KB chunks).\n" +
          "No aparelho real, cada arquivo é salvo como .cpv cifrado e pode ser montado no Windows Explorer via WebDAV HTTPS (unidade Z:\\)."
      }
    ],
    [
      "Documentos/Chaves-Recuperacao.txt",
      {
        item: {
          name: "Chaves-Recuperacao.txt",
          path: "Documentos/Chaves-Recuperacao.txt",
          isDirectory: false,
          sizeBytes: 92,
          lastModifiedMs: Date.now() - 7_200_000,
          mimeType: "text/plain; charset=utf-8",
          etag: '"keys-1"'
        },
        text: "Exemplo de arquivo protegido dentro da pasta Documentos no modo demo."
      }
    ]
  ]);

  private computeDemoVaultStatus(): VaultStatusDto {
    let used = 0;
    let fileCount = 0;
    for (const entry of this.demoVault.values()) {
      if (!entry.item.isDirectory) {
        used += entry.item.sizeBytes;
        fileCount += 1;
      }
    }
    return {
      unlocked: this.vaultUnlocked,
      activeVolumePath: "Armazenamento interno do aparelho (/vault)",
      usedBytes: used,
      quotaBytes: this.vaultQuotaBytes,
      freeDiskBytes: 41.5 * 1024 ** 3,
      fileCount,
      webDavBytesIn: this.vaultBytesIn,
      webDavBytesOut: this.vaultBytesOut
    };
  }

  async getVaultStatus(): Promise<VaultStatusDto> {
    return this.computeDemoVaultStatus();
  }

  async unlockVault(_token: string, password: string): Promise<VaultStatusDto> {
    if (password.length < 8) throw new Error("A senha mestra deve ter pelo menos 8 caracteres.");
    this.vaultUnlocked = true;
    return this.computeDemoVaultStatus();
  }

  async lockVault(): Promise<VaultStatusDto> {
    this.vaultUnlocked = false;
    return this.computeDemoVaultStatus();
  }

  async updateVaultQuota(_token: string, quotaBytes: number): Promise<VaultStatusDto> {
    this.vaultQuotaBytes = quotaBytes;
    return this.computeDemoVaultStatus();
  }

  async listVault(_token: string, path: string): Promise<VaultListResponse> {
    const clean = path.replace(/^\/+|\/+$/g, "");
    const prefix = clean ? `${clean}/` : "";
    const items: VaultItemDto[] = [];
    for (const entry of this.demoVault.values()) {
      if (!entry.item.path.startsWith(prefix)) continue;
      const rest = entry.item.path.slice(prefix.length);
      if (rest && !rest.includes("/")) {
        items.push(entry.item);
      }
    }
    items.sort((a, b) => Number(b.isDirectory) - Number(a.isDirectory) || a.name.localeCompare(b.name));
    return {
      path: clean,
      items,
      status: this.computeDemoVaultStatus()
    };
  }

  async createVaultFolder(_token: string, path: string): Promise<VaultItemDto> {
    if (!this.vaultUnlocked) throw new Error("Cofre trancado. Desbloqueie primeiro.");
    const clean = path.replace(/^\/+|\/+$/g, "");
    if (!clean) throw new Error("Nome da pasta obrigatório.");
    if (this.demoVault.has(clean)) throw new Error("Já existe um item com este nome.");
    const name = clean.split("/").pop()!;
    const item: VaultItemDto = {
      name,
      path: clean,
      isDirectory: true,
      sizeBytes: 0,
      lastModifiedMs: Date.now(),
      mimeType: "inode/directory",
      etag: `"dir-${Date.now()}"`
    };
    this.demoVault.set(clean, { item });
    return item;
  }

  async uploadVaultFile(
    _token: string,
    targetPath: string,
    file: File,
    onProgress?: (percent: number) => void
  ): Promise<VaultItemDto> {
    if (!this.vaultUnlocked) throw new Error("Cofre trancado. Desbloqueie primeiro.");
    const clean = targetPath.replace(/^\/+|\/+$/g, "");
    const name = clean.split("/").pop()!;
    if (onProgress) onProgress(50);
    const isText =
      file.type.startsWith("text/") || /\.(txt|md|json|csv|log)$/i.test(file.name);
    const text = isText ? await file.text() : undefined;
    const url = typeof URL.createObjectURL === "function" ? URL.createObjectURL(file) : undefined;
    const item: VaultItemDto = {
      name,
      path: clean,
      isDirectory: false,
      sizeBytes: file.size,
      lastModifiedMs: Date.now(),
      mimeType: file.type || "application/octet-stream",
      etag: `"file-${Date.now()}"`
    };
    this.demoVault.set(clean, { item, text, url });
    this.vaultBytesIn += file.size;
    if (onProgress) onProgress(100);
    return item;
  }

  async moveVaultItem(_token: string, srcPath: string, destPath: string): Promise<VaultItemDto> {
    if (!this.vaultUnlocked) throw new Error("Cofre trancado. Desbloqueie primeiro.");
    const src = srcPath.replace(/^\/+|\/+$/g, "");
    const dst = destPath.replace(/^\/+|\/+$/g, "");
    const entry = this.demoVault.get(src);
    if (!entry) throw new Error("Item não encontrado.");
    this.demoVault.delete(src);
    const newName = dst.split("/").pop()!;
    const updated: VaultItemDto = { ...entry.item, name: newName, path: dst, lastModifiedMs: Date.now() };
    this.demoVault.set(dst, { ...entry, item: updated });
    return updated;
  }

  async deleteVaultItem(_token: string, path: string): Promise<void> {
    if (!this.vaultUnlocked) throw new Error("Cofre trancado. Desbloqueie primeiro.");
    const clean = path.replace(/^\/+|\/+$/g, "");
    for (const key of Array.from(this.demoVault.keys())) {
      if (key === clean || key.startsWith(`${clean}/`)) {
        this.demoVault.delete(key);
      }
    }
  }

  getVaultFileUrlWithTicket(_ticket: string, path: string): string {
    const clean = path.replace(/^\/+|\/+$/g, "");
    const entry = this.demoVault.get(clean);
    if (entry?.url) return entry.url;
    if (entry?.text) {
      return `data:text/plain;charset=utf-8,${encodeURIComponent(entry.text)}`;
    }
    return "#";
  }

  async readVaultText(_token: string, path: string): Promise<string> {
    if (!this.vaultUnlocked) throw new Error("Cofre trancado.");
    const clean = path.replace(/^\/+|\/+$/g, "");
    const entry = this.demoVault.get(clean);
    if (!entry) throw new Error("Arquivo não encontrado.");
    this.vaultBytesOut += entry.item.sizeBytes;
    return entry.text ?? "(Conteúdo binário em modo demo)";
  }

  private buildSnapshot(): SystemTelemetrySnapshot {
    return {
      deviceModel: "Moto G8 Power (Demo)",
      androidVersion: "13 (LineageOS 20)",
      lanIp: "192.168.1.55",
      hostname: "celpoint.local",
      httpsPort: 8443,
      uptimeSeconds: this.uptime,
      battery: {
        levelPercent: this.batteryPercent,
        temperatureC: 32.4,
        voltageMv: 3890,
        isPlugged: true,
        chargeState: this.policy.enabled && this.paused ? "PAUSED_BY_POLICY" : "CHARGING",
        driverName: "charging_enabled"
      },
      thermalLevel: "NORMAL",
      chargePolicy: this.policy,
      rootStatus: {
        rootAvailable: true,
        detectedDriver: "charging_enabled",
        probedNodes: ["/sys/class/power_supply/battery/charging_enabled", "acc (Magisk CLI)"]
      },
      storageVolumes: [
        {
          name: "Interno",
          path: "/data/user/0/com.celpoint.app/files",
          totalBytes: 64 * 1024 ** 3,
          freeBytes: 41.5 * 1024 ** 3,
          removable: false
        },
        {
          name: "Cartão MicroSD",
          path: "/storage/6A3F-1B02",
          totalBytes: 128 * 1024 ** 3,
          freeBytes: 112 * 1024 ** 3,
          removable: true
        }
      ],
      memoryUsedMb: 1180,
      memoryTotalMb: 4096
    };
  }
}
