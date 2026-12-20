export type ThermalLevel = "NORMAL" | "THROTTLE" | "CRITICAL";

export type ChargeControlState =
  | "CHARGING"
  | "PAUSED_BY_POLICY"
  | "ON_BATTERY_UPS"
  | "UNSUPPORTED";

export interface BatteryTelemetry {
  levelPercent: number;
  temperatureC: number;
  voltageMv: number;
  isPlugged: boolean;
  chargeState: ChargeControlState;
  driverName: string | null;
}

export interface ChargePolicyConfig {
  enabled: boolean;
  minPercent: number;
  maxPercent: number;
}

export interface StorageVolumeInfo {
  name: string;
  path: string;
  totalBytes: number;
  freeBytes: number;
  removable: boolean;
}

export interface RootStatus {
  rootAvailable: boolean;
  detectedDriver: string | null;
  probedNodes: string[];
}

export interface LogEntry {
  timestampMs: number;
  level: "INFO" | "WARN" | "ERROR" | string;
  tag: string;
  message: string;
}

export interface SystemTelemetrySnapshot {
  deviceModel: string;
  androidVersion: string;
  lanIp: string;
  hostname: string;
  httpsPort: number;
  uptimeSeconds: number;
  battery: BatteryTelemetry;
  thermalLevel: ThermalLevel;
  chargePolicy: ChargePolicyConfig;
  rootStatus: RootStatus;
  storageVolumes: StorageVolumeInfo[];
  memoryUsedMb: number;
  memoryTotalMb: number;
}

export interface AuthStatusResponse {
  initialized: boolean;
  authenticated: boolean;
}

export interface VaultStatusDto {
  unlocked: boolean;
  activeVolumePath: string;
  usedBytes: number;
  quotaBytes: number;
  freeDiskBytes: number;
  fileCount: number;
  webDavBytesIn: number;
  webDavBytesOut: number;
}

export interface VaultItemDto {
  name: string;
  path: string;
  isDirectory: boolean;
  sizeBytes: number;
  lastModifiedMs: number;
  mimeType: string;
  etag: string;
}

export interface VaultListResponse {
  path: string;
  items: VaultItemDto[];
  status: VaultStatusDto;
}

export type CameraArmMode = "AUTO_PRESENCE" | "ARMED" | "DISARMED";
export type CameraRecordingState = "STOPPED" | "TIMELAPSE" | "RECORDING_EVENT" | "THERMAL_PAUSED";

export interface PresenceDevice {
  name: string;
  ipOrMac: string;
  enabled: boolean;
}

export interface CameraConfig {
  enabled: boolean;
  armMode: CameraArmMode;
  resolution: "720p" | "1080p" | string;
  cameraLens: "back" | "front" | string;
  timelapseIntervalSec: number;
  clipLingerSec: number;
  preBufferSec: number;
  motionSensitivity: number;
  motionMaskSpec: string;
  edgeAiEnabled: boolean;
  edgeAiLabels: string[];
  edgeAiMinConfidence: number;
  rtspEnabled: boolean;
  rtspPort: number;
  storageMode: "internal" | "removable" | string;
  storageCapBytes: number;
  timelapseRetentionDays: number;
  eventRetentionDays: number;
  nightExposureBoost: boolean;
  tamperSensitivityG: number;
  lowLightLuxThreshold: number;
  presenceDevices: PresenceDevice[];
  presenceGraceSec: number;
  alertCooldownSec: number;
}

export interface AlertChannelConfigPayload {
  telegramEnabled: boolean;
  telegramBotToken: string;
  telegramChatId: string;
  ntfyEnabled: boolean;
  ntfyServerUrl: string;
  ntfyTopic: string;
  ntfyToken: string;
  smtpEnabled: boolean;
  smtpHost: string;
  smtpPort: number;
  smtpUser: string;
  smtpPassword: string;
  smtpTo: string;
  smtpStartTls: boolean;
}

export interface AlertChannelConfigPublic {
  telegramEnabled: boolean;
  hasTelegramBotToken: boolean;
  telegramChatId: string;
  ntfyEnabled: boolean;
  ntfyServerUrl: string;
  ntfyTopic: string;
  hasNtfyToken: boolean;
  smtpEnabled: boolean;
  smtpHost: string;
  smtpPort: number;
  smtpUser: string;
  hasSmtpPassword: boolean;
  smtpTo: string;
  smtpStartTls: boolean;
}

export interface CameraEventRecord {
  id: string;
  timestampMs: number;
  type: string;
  confidence: number;
  detectedLabels: string[];
  clipFilename?: string | null;
  snapshotFilename?: string | null;
  durationSec: number;
  sizeBytes: number;
  summary: string;
}

export interface CameraMediaItem {
  filename: string;
  kind: "clip" | "timelapse" | "snapshot" | string;
  sizeBytes: number;
  lastModifiedMs: number;
  mimeType: string;
}

export interface PresenceStatus {
  mode: CameraArmMode;
  armed: boolean;
  homeDetected: boolean;
  matchedDevices: string[];
  lastSeenHomeMs: number;
  reason: string;
}

export interface SensorTelemetry {
  ambientLux?: number | null;
  lowLightActive: boolean;
  tamperTriggeredAtMs?: number | null;
  accelDeltaG: number;
}

export interface CameraStatusSnapshot {
  cameraPermissionGranted: boolean;
  active: boolean;
  recordingState: CameraRecordingState;
  armed: boolean;
  armReason: string;
  rtspRunning: boolean;
  rtspUrl?: string | null;
  rtspClientConnected: boolean;
  rtspUsername: string;
  rtspHasPassword: boolean;
  activeStoragePath: string;
  removableStorageAvailable?: boolean;
  storageUsedBytes: number;
  storageCapBytes: number;
  storageFreeBytes: number;
  clipCount: number;
  timelapseCount: number;
  edgeAiBackend: string;
  edgeAiModelLoaded: boolean;
  lastError?: string | null;
  presence: PresenceStatus;
  sensors: SensorTelemetry;
  lastEvent?: CameraEventRecord | null;
}

export interface AlertTestResult {
  ok: boolean;
  channelResults: Record<string, string>;
}

export interface RtspCredentialsResponse {
  username: string;
  password: string;
  rtspUrl: string;
}

export interface PresenceWebhookTokenResponse {
  ticket: string;
  expiresInSeconds: number;
}

export interface TelemetrySubscription {
  close: () => void;
}

export interface CelpointClient {
  readonly isDemo: boolean;
  getAuthStatus(token?: string | null): Promise<AuthStatusResponse>;
  setupPassword(password: string): Promise<string>;
  login(password: string): Promise<string>;
  logout(token: string): Promise<void>;
  createTicket(token: string, scope: string): Promise<string>;
  getTelemetry(token: string): Promise<SystemTelemetrySnapshot>;
  updateChargePolicy(token: string, policy: ChargePolicyConfig): Promise<ChargePolicyConfig>;
  probeRoot(token: string): Promise<RootStatus>;
  getLogs(token: string, limit?: number): Promise<LogEntry[]>;
  subscribeTelemetry(
    token: string,
    onTelemetry: (snap: SystemTelemetrySnapshot) => void,
    onLog: (entry: LogEntry) => void,
    onCameraEvent?: (event: CameraEventRecord) => void
  ): TelemetrySubscription;
  getCaCertUrl(): string;
  getCameraStatus(token: string): Promise<CameraStatusSnapshot>;
  getCameraConfig(token: string): Promise<CameraConfig>;
  updateCameraConfig(token: string, config: CameraConfig): Promise<CameraConfig>;
  updateCameraMask(token: string, motionMaskSpec: string): Promise<CameraConfig>;
  updateCameraArm(token: string, armMode: CameraArmMode): Promise<CameraStatusSnapshot>;
  startCamera(token: string): Promise<CameraStatusSnapshot>;
  stopCamera(token: string): Promise<CameraStatusSnapshot>;
  getRtspCredentials(token: string): Promise<RtspCredentialsResponse>;
  rotateRtspPassword(token: string): Promise<RtspCredentialsResponse>;
  createPresenceWebhookToken(token: string): Promise<PresenceWebhookTokenResponse>;
  revokePresenceWebhookTokens(token: string): Promise<void>;
  getCameraSnapshotUrlWithTicket(ticket: string): string;
  listCameraEvents(token: string, limit?: number): Promise<CameraEventRecord[]>;
  listCameraMedia(token: string, kind?: string): Promise<CameraMediaItem[]>;
  getCameraMediaUrlWithTicket(
    ticket: string,
    kind: string,
    filename: string,
    download?: boolean
  ): string;
  deleteCameraMedia(token: string, kind: string, filename: string): Promise<void>;
  getAlertConfig(token: string): Promise<AlertChannelConfigPublic>;
  updateAlertConfig(token: string, config: AlertChannelConfigPayload): Promise<AlertChannelConfigPublic>;
  testAlert(token: string, channel?: string): Promise<AlertTestResult>;
  getVaultStatus(token: string): Promise<VaultStatusDto>;
  unlockVault(token: string, password: string): Promise<VaultStatusDto>;
  lockVault(token: string): Promise<VaultStatusDto>;
  updateVaultQuota(token: string, quotaBytes: number): Promise<VaultStatusDto>;
  listVault(token: string, path: string): Promise<VaultListResponse>;
  createVaultFolder(token: string, path: string): Promise<VaultItemDto>;
  uploadVaultFile(
    token: string,
    targetPath: string,
    file: File,
    onProgress?: (percent: number) => void
  ): Promise<VaultItemDto>;
  moveVaultItem(token: string, srcPath: string, destPath: string): Promise<VaultItemDto>;
  deleteVaultItem(token: string, path: string): Promise<void>;
  getVaultFileUrlWithTicket(ticket: string, path: string, download?: boolean): string;
  readVaultText(token: string, path: string): Promise<string>;
}

export function validateChargePolicy(policy: ChargePolicyConfig): string | null {
  if (!Number.isInteger(policy.minPercent) || policy.minPercent < 20 || policy.minPercent > 90) {
    return "O limite mínimo deve ficar entre 20% e 90%.";
  }
  if (!Number.isInteger(policy.maxPercent) || policy.maxPercent < 25 || policy.maxPercent > 95) {
    return "O limite máximo deve ficar entre 25% e 95%.";
  }
  if (policy.maxPercent - policy.minPercent < 5) {
    return "A diferença entre o máximo e o mínimo deve ser de pelo menos 5%.";
  }
  return null;
}

export class HttpCelpointClient implements CelpointClient {
  readonly isDemo = false;

  constructor(private readonly baseUrl: string = "") {}

  private async requestJson<T>(
    path: string,
    options: RequestInit = {},
    token?: string | null
  ): Promise<T> {
    const headers = new Headers(options.headers);
    if (!headers.has("Content-Type") && options.body) {
      headers.set("Content-Type", "application/json");
    }
    if (token) {
      headers.set("Authorization", `Bearer ${token}`);
    }

    const res = await fetch(`${this.baseUrl}${path}`, { ...options, headers });
    const data = await res.json().catch(() => ({}));
    if (!res.ok) {
      const msg = typeof data?.error === "string" ? data.error : `Erro HTTP ${res.status}`;
      throw new Error(msg);
    }
    return data as T;
  }

  private async requestVoid(
    path: string,
    options: RequestInit = {},
    token?: string | null
  ): Promise<void> {
    const headers = new Headers(options.headers);
    if (token) {
      headers.set("Authorization", `Bearer ${token}`);
    }
    const res = await fetch(`${this.baseUrl}${path}`, { ...options, headers });
    if (!res.ok) {
      const data = await res.json().catch(() => ({}));
      throw new Error(typeof data?.error === "string" ? data.error : `Erro HTTP ${res.status}`);
    }
  }

  getAuthStatus(token?: string | null): Promise<AuthStatusResponse> {
    return this.requestJson<AuthStatusResponse>("/api/v1/auth/status", {}, token);
  }

  async setupPassword(password: string): Promise<string> {
    const data = await this.requestJson<{ token: string }>("/api/v1/auth/setup", {
      method: "POST",
      body: JSON.stringify({ password })
    });
    return data.token;
  }

  async login(password: string): Promise<string> {
    const data = await this.requestJson<{ token: string }>("/api/v1/auth/login", {
      method: "POST",
      body: JSON.stringify({ password })
    });
    return data.token;
  }

  async logout(token: string): Promise<void> {
    await fetch(`${this.baseUrl}/api/v1/auth/logout`, {
      method: "POST",
      headers: { Authorization: `Bearer ${token}` }
    });
  }

  async createTicket(token: string, scope: string): Promise<string> {
    const data = await this.requestJson<{ ticket: string }>(
      "/api/v1/auth/ticket",
      { method: "POST", body: JSON.stringify({ scope }) },
      token
    );
    return data.ticket;
  }

  getTelemetry(token: string): Promise<SystemTelemetrySnapshot> {
    return this.requestJson<SystemTelemetrySnapshot>("/api/v1/system/telemetry", {}, token);
  }

  updateChargePolicy(token: string, policy: ChargePolicyConfig): Promise<ChargePolicyConfig> {
    return this.requestJson<ChargePolicyConfig>(
      "/api/v1/system/charge-policy",
      { method: "PUT", body: JSON.stringify(policy) },
      token
    );
  }

  probeRoot(token: string): Promise<RootStatus> {
    return this.requestJson<RootStatus>("/api/v1/system/root-probe", { method: "POST" }, token);
  }

  getLogs(token: string, limit = 100): Promise<LogEntry[]> {
    return this.requestJson<LogEntry[]>(`/api/v1/system/logs?limit=${limit}`, {}, token);
  }

  subscribeTelemetry(
    token: string,
    onTelemetry: (snap: SystemTelemetrySnapshot) => void,
    onLog: (entry: LogEntry) => void,
    onCameraEvent?: (event: CameraEventRecord) => void
  ): TelemetrySubscription {
    let closed = false;
    let socket: WebSocket | null = null;
    let reconnectTimer: number | undefined;

    const connect = async () => {
      if (closed) return;
      try {
        const ticket = await this.createTicket(token, "ws");
        if (closed) return;
        const loc = window.location;
        const proto = loc.protocol === "https:" ? "wss:" : "ws:";
        const wsBase = this.baseUrl
          ? this.baseUrl.replace(/^http/, "ws")
          : `${proto}//${loc.host}`;
        socket = new WebSocket(`${wsBase}/ws/telemetry?ticket=${encodeURIComponent(ticket)}`);
        socket.onmessage = (event) => {
          try {
            const parsed = JSON.parse(String(event.data));
            if (parsed.type === "telemetry" && parsed.data) {
              onTelemetry(parsed.data as SystemTelemetrySnapshot);
            } else if (parsed.type === "log" && parsed.data) {
              onLog(parsed.data as LogEntry);
            } else if (parsed.type === "camera_event" && parsed.data && onCameraEvent) {
              onCameraEvent(parsed.data as CameraEventRecord);
            }
          } catch {
            // Ignore malformed frame
          }
        };
        socket.onclose = () => {
          if (!closed) {
            reconnectTimer = window.setTimeout(connect, 3000);
          }
        };
      } catch {
        if (!closed) {
          reconnectTimer = window.setTimeout(connect, 4000);
        }
      }
    };

    connect();

    return {
      close: () => {
        closed = true;
        if (reconnectTimer !== undefined) {
          window.clearTimeout(reconnectTimer);
        }
        socket?.close();
      }
    };
  }

  getCaCertUrl(): string {
    if (this.baseUrl) return `${this.baseUrl}/ca.crt`;
    if (window.location.protocol === "https:") {
      return `http://${window.location.hostname}:8080/ca.crt`;
    }
    return "/ca.crt";
  }

  getCameraStatus(token: string): Promise<CameraStatusSnapshot> {
    return this.requestJson<CameraStatusSnapshot>("/api/v1/camera/status", {}, token);
  }

  getCameraConfig(token: string): Promise<CameraConfig> {
    return this.requestJson<CameraConfig>("/api/v1/camera/config", {}, token);
  }

  updateCameraConfig(token: string, config: CameraConfig): Promise<CameraConfig> {
    return this.requestJson<CameraConfig>(
      "/api/v1/camera/config",
      { method: "PUT", body: JSON.stringify(config) },
      token
    );
  }

  updateCameraMask(token: string, motionMaskSpec: string): Promise<CameraConfig> {
    return this.requestJson<CameraConfig>(
      "/api/v1/camera/mask",
      { method: "PUT", body: JSON.stringify({ motionMaskSpec }) },
      token
    );
  }

  updateCameraArm(token: string, armMode: CameraArmMode): Promise<CameraStatusSnapshot> {
    return this.requestJson<CameraStatusSnapshot>(
      "/api/v1/camera/arm",
      { method: "PUT", body: JSON.stringify({ armMode }) },
      token
    );
  }

  startCamera(token: string): Promise<CameraStatusSnapshot> {
    return this.requestJson<CameraStatusSnapshot>("/api/v1/camera/start", { method: "POST" }, token);
  }

  stopCamera(token: string): Promise<CameraStatusSnapshot> {
    return this.requestJson<CameraStatusSnapshot>("/api/v1/camera/stop", { method: "POST" }, token);
  }

  getRtspCredentials(token: string): Promise<RtspCredentialsResponse> {
    return this.requestJson<RtspCredentialsResponse>(
      "/api/v1/camera/rtsp/credentials",
      { method: "POST" },
      token
    );
  }

  rotateRtspPassword(token: string): Promise<RtspCredentialsResponse> {
    return this.requestJson<RtspCredentialsResponse>(
      "/api/v1/camera/rtsp/rotate-password",
      { method: "POST" },
      token
    );
  }

  getCameraSnapshotUrlWithTicket(ticket: string): string {
    return `${this.baseUrl}/api/v1/camera/snapshot?ticket=${encodeURIComponent(ticket)}&t=${Date.now()}`;
  }

  listCameraEvents(token: string, limit = 100): Promise<CameraEventRecord[]> {
    return this.requestJson<CameraEventRecord[]>(`/api/v1/camera/events?limit=${limit}`, {}, token);
  }

  listCameraMedia(token: string, kind?: string): Promise<CameraMediaItem[]> {
    const q = kind ? `?kind=${encodeURIComponent(kind)}` : "";
    return this.requestJson<CameraMediaItem[]>(`/api/v1/camera/media${q}`, {}, token);
  }

  getCameraMediaUrlWithTicket(
    ticket: string,
    kind: string,
    filename: string,
    download = false
  ): string {
    return `${this.baseUrl}/api/v1/camera/media/${encodeURIComponent(kind)}/${encodeURIComponent(
      filename
    )}?download=${download ? "1" : "0"}&ticket=${encodeURIComponent(ticket)}`;
  }

  deleteCameraMedia(token: string, kind: string, filename: string): Promise<void> {
    return this.requestVoid(
      `/api/v1/camera/media/${encodeURIComponent(kind)}/${encodeURIComponent(filename)}`,
      { method: "DELETE" },
      token
    );
  }

  getAlertConfig(token: string): Promise<AlertChannelConfigPublic> {
    return this.requestJson<AlertChannelConfigPublic>("/api/v1/camera/alerts/config", {}, token);
  }

  updateAlertConfig(
    token: string,
    config: AlertChannelConfigPayload
  ): Promise<AlertChannelConfigPublic> {
    return this.requestJson<AlertChannelConfigPublic>(
      "/api/v1/camera/alerts/config",
      { method: "PUT", body: JSON.stringify(config) },
      token
    );
  }

  testAlert(token: string, channel = "all"): Promise<AlertTestResult> {
    return this.requestJson<AlertTestResult>(
      "/api/v1/camera/alerts/test",
      { method: "POST", body: JSON.stringify({ channel }) },
      token
    );
  }

  createPresenceWebhookToken(token: string): Promise<PresenceWebhookTokenResponse> {
    return this.requestJson<PresenceWebhookTokenResponse>(
      "/api/v1/camera/presence/webhook-token",
      { method: "POST" },
      token
    );
  }

  revokePresenceWebhookTokens(token: string): Promise<void> {
    return this.requestVoid("/api/v1/camera/presence/webhook-token/revoke", { method: "POST" }, token);
  }

  getVaultStatus(token: string): Promise<VaultStatusDto> {
    return this.requestJson<VaultStatusDto>("/api/v1/vault/status", {}, token);
  }

  unlockVault(token: string, password: string): Promise<VaultStatusDto> {
    return this.requestJson<VaultStatusDto>(
      "/api/v1/vault/unlock",
      { method: "POST", body: JSON.stringify({ password }) },
      token
    );
  }

  lockVault(token: string): Promise<VaultStatusDto> {
    return this.requestJson<VaultStatusDto>("/api/v1/vault/lock", { method: "POST" }, token);
  }

  updateVaultQuota(token: string, quotaBytes: number): Promise<VaultStatusDto> {
    return this.requestJson<VaultStatusDto>(
      "/api/v1/vault/quota",
      { method: "PUT", body: JSON.stringify({ quotaBytes }) },
      token
    );
  }

  listVault(token: string, path: string): Promise<VaultListResponse> {
    return this.requestJson<VaultListResponse>(
      `/api/v1/vault/list?path=${encodeURIComponent(path)}`,
      {},
      token
    );
  }

  createVaultFolder(token: string, path: string): Promise<VaultItemDto> {
    return this.requestJson<VaultItemDto>(
      "/api/v1/vault/mkdir",
      { method: "POST", body: JSON.stringify({ path }) },
      token
    );
  }

  uploadVaultFile(
    token: string,
    targetPath: string,
    file: File,
    onProgress?: (percent: number) => void
  ): Promise<VaultItemDto> {
    return new Promise((resolve, reject) => {
      const xhr = new XMLHttpRequest();
      xhr.open(
        "PUT",
        `${this.baseUrl}/api/v1/vault/upload?path=${encodeURIComponent(targetPath)}`
      );
      xhr.setRequestHeader("Authorization", `Bearer ${token}`);
      xhr.upload.onprogress = (evt) => {
        if (evt.lengthComputable && onProgress) {
          onProgress(Math.round((evt.loaded / evt.total) * 100));
        }
      };
      xhr.onload = () => {
        try {
          const parsed = JSON.parse(xhr.responseText || "{}");
          if (xhr.status >= 200 && xhr.status < 300) {
            resolve(parsed as VaultItemDto);
          } else {
            reject(new Error(parsed?.error || `Falha no upload (HTTP ${xhr.status})`));
          }
        } catch {
          reject(new Error(`Falha no upload (HTTP ${xhr.status})`));
        }
      };
      xhr.onerror = () => reject(new Error("Erro de rede durante o upload."));
      xhr.send(file);
    });
  }

  moveVaultItem(token: string, srcPath: string, destPath: string): Promise<VaultItemDto> {
    return this.requestJson<VaultItemDto>(
      "/api/v1/vault/move",
      { method: "POST", body: JSON.stringify({ srcPath, destPath, overwrite: true }) },
      token
    );
  }

  deleteVaultItem(token: string, path: string): Promise<void> {
    return this.requestVoid(
      `/api/v1/vault/item?path=${encodeURIComponent(path)}`,
      { method: "DELETE" },
      token
    );
  }

  getVaultFileUrlWithTicket(ticket: string, path: string, download = false): string {
    return `${this.baseUrl}/api/v1/vault/file?path=${encodeURIComponent(path)}&download=${
      download ? "1" : "0"
    }&ticket=${encodeURIComponent(ticket)}`;
  }

  async readVaultText(token: string, path: string): Promise<string> {
    const res = await fetch(
      `${this.baseUrl}/api/v1/vault/file?path=${encodeURIComponent(path)}`,
      {
        headers: {
          Authorization: `Bearer ${token}`,
          Range: "bytes=0-262143"
        }
      }
    );
    if (!res.ok && res.status !== 206) {
      const data = await res.json().catch(() => ({}));
      throw new Error(data?.error || `Erro HTTP ${res.status}`);
    }
    return res.text();
  }
}
