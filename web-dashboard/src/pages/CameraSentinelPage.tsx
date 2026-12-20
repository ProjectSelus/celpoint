import React, { useCallback, useEffect, useId, useRef, useState } from "react";
import {
  AlertTriangle,
  Bell,
  Camera,
  CheckCircle2,
  Download,
  Eye,
  Film,
  HardDrive,
  KeyRound,
  Play,
  Plus,
  RefreshCw,
  Shield,
  ShieldAlert,
  ShieldOff,
  Square,
  Trash2,
  Video,
  Wifi,
  X
} from "lucide-react";
import {
  AlertChannelConfigPayload,
  AlertChannelConfigPublic,
  CameraArmMode,
  CameraConfig,
  CameraEventRecord,
  CameraMediaItem,
  CameraStatusSnapshot,
  CelpointClient
} from "../api/celpointClient";
import { formatBytes } from "../utils/format";

interface CameraSentinelPageProps {
  client: CelpointClient;
  token: string;
  latestCameraEvent?: CameraEventRecord | null;
}

interface ParsedMask {
  cols: number;
  rows: number;
  cells: boolean[];
}

interface NumericDrafts {
  motionSensitivity: string;
  preBufferSec: string;
  timelapseIntervalSec: string;
  clipLingerSec: string;
  storageCapGb: string;
  timelapseRetentionDays: string;
  eventRetentionDays: string;
  presenceGraceSec: string;
  alertCooldownSec: string;
  rtspPort: string;
  smtpPort: string;
}

function parseMaskSpec(spec: string): ParsedMask {
  const m = /^g(\d+)x(\d+):([0-9a-fA-F]+)$/.exec(spec.trim());
  if (!m) {
    return { cols: 16, rows: 12, cells: new Array(192).fill(false) };
  }
  const cols = Number(m[1]);
  const rows = Number(m[2]);
  if (!((cols === 16 && rows === 12) || (cols === 32 && rows === 24))) {
    return { cols: 16, rows: 12, cells: new Array(192).fill(false) };
  }
  const hex = m[3];
  const total = cols * rows;
  const cells = new Array<boolean>(total).fill(false);
  for (let i = 0; i < total; i++) {
    const byteIdx = i >> 3;
    const hexPair = hex.slice(byteIdx * 2, byteIdx * 2 + 2);
    if (hexPair.length < 2) break;
    const b = parseInt(hexPair, 16);
    const bit = 7 - (i & 7);
    cells[i] = (b & (1 << bit)) !== 0;
  }
  return { cols, rows, cells };
}

function resampleMask(mask: ParsedMask, targetCols: number, targetRows: number): ParsedMask {
  const cells = new Array<boolean>(targetCols * targetRows).fill(false);
  for (let r = 0; r < targetRows; r++) {
    const sr = Math.min(mask.rows - 1, Math.floor((r * mask.rows) / targetRows));
    for (let c = 0; c < targetCols; c++) {
      const sc = Math.min(mask.cols - 1, Math.floor((c * mask.cols) / targetCols));
      cells[r * targetCols + c] = mask.cells[sr * mask.cols + sc];
    }
  }
  return { cols: targetCols, rows: targetRows, cells };
}

function encodeMaskSpec(cols: number, rows: number, cells: boolean[]): string {
  const total = cols * rows;
  const bytes = new Uint8Array(Math.ceil(total / 8));
  for (let i = 0; i < total; i++) {
    if (cells[i]) {
      const b = i >> 3;
      const bit = 7 - (i & 7);
      bytes[b] |= 1 << bit;
    }
  }
  const hex = Array.from(bytes, (b) => b.toString(16).padStart(2, "0")).join("");
  return `g${cols}x${rows}:${hex}`;
}

function armModeLabel(mode: CameraArmMode): string {
  switch (mode) {
    case "AUTO_PRESENCE":
      return "Automático (Presença na LAN)";
    case "ARMED":
      return "Armada";
    case "DISARMED":
      return "Desarmada";
  }
}

function parseIntBounded(raw: string, label: string, min: number, max: number): number {
  const trimmed = raw.trim();
  if (!/^-?\d+$/.test(trimmed)) {
    throw new Error(`${label} deve ser um número inteiro válido.`);
  }
  const num = Number(trimmed);
  if (!Number.isFinite(num) || num < min || num > max) {
    throw new Error(`${label} deve ficar entre ${min} e ${max}.`);
  }
  return num;
}

export const CameraSentinelPage: React.FC<CameraSentinelPageProps> = ({
  client,
  token,
  latestCameraEvent
}) => {
  const [status, setStatus] = useState<CameraStatusSnapshot | null>(null);
  const [config, setConfig] = useState<CameraConfig | null>(null);
  const [numDrafts, setNumDrafts] = useState<NumericDrafts>({
    motionSensitivity: "5",
    preBufferSec: "6",
    timelapseIntervalSec: "5",
    clipLingerSec: "15",
    storageCapGb: "4",
    timelapseRetentionDays: "3",
    eventRetentionDays: "14",
    presenceGraceSec: "300",
    alertCooldownSec: "60",
    rtspPort: "8554",
    smtpPort: "587"
  });
  const [events, setEvents] = useState<CameraEventRecord[]>([]);
  const [media, setMedia] = useState<CameraMediaItem[]>([]);
  const [alertPublic, setAlertPublic] = useState<AlertChannelConfigPublic | null>(null);
  const [alertDraft, setAlertDraft] = useState<AlertChannelConfigPayload>({
    telegramEnabled: false,
    telegramBotToken: "",
    telegramChatId: "",
    ntfyEnabled: false,
    ntfyServerUrl: "https://ntfy.sh",
    ntfyTopic: "",
    ntfyToken: "",
    smtpEnabled: false,
    smtpHost: "",
    smtpPort: 587,
    smtpUser: "",
    smtpPassword: "",
    smtpTo: "",
    smtpStartTls: true
  });

  const [snapshotUrl, setSnapshotUrl] = useState<string>("");
  const [snapshotBroken, setSnapshotBroken] = useState(false);
  const [snapshotAspect, setSnapshotAspect] = useState<{ w: number; h: number }>({ w: 16, h: 9 });
  const [revealedRtspUrl, setRevealedRtspUrl] = useState<string | null>(null);
  const [webhookToken, setWebhookToken] = useState<string | null>(null);
  const [mask, setMask] = useState<ParsedMask>({ cols: 16, rows: 12, cells: new Array(192).fill(false) });
  const [focusedCellIdx, setFocusedCellIdx] = useState(0);
  const cellRefs = useRef<Array<HTMLButtonElement | null>>([]);
  const [paintingMode, setPaintingMode] = useState<boolean | null>(null);
  const lastPointerDownRef = useRef<{ idx: number; ts: number } | null>(null);

  const [newDeviceName, setNewDeviceName] = useState("");
  const [newDeviceHost, setNewDeviceHost] = useState("");

  const [mediaTab, setMediaTab] = useState<"events" | "clip" | "timelapse" | "snapshot">("events");
  const [confirmDelete, setConfirmDelete] = useState<{ kind: string; filename: string } | null>(null);
  const [playerMedia, setPlayerMedia] = useState<{
    kind: string;
    filename: string;
    title: string;
    url: string;
    isDemo: boolean;
    isVideo: boolean;
  } | null>(null);
  const dialogRef = useRef<HTMLDialogElement | null>(null);
  const dialogTitleId = useId();

  const [busy, setBusy] = useState(false);
  const [feedback, setFeedback] = useState<string | null>(null);
  const [errorMsg, setErrorMsg] = useState<string | null>(null);

  const loadSnapshot = useCallback(async () => {
    try {
      const ticket = await client.createTicket(token, "camera:live");
      setSnapshotBroken(false);
      setSnapshotUrl(client.getCameraSnapshotUrlWithTicket(ticket));
    } catch {
      // Sem frame ainda
    }
  }, [client, token]);

  const refreshLiveState = useCallback(async () => {
    const [st, evs, med] = await Promise.all([
      client.getCameraStatus(token),
      client.listCameraEvents(token, 50),
      client.listCameraMedia(token)
    ]);
    setStatus(st);
    setEvents(evs);
    setMedia(med);
    return st;
  }, [client, token]);

  const loadConfigs = useCallback(async () => {
    const [cfg, al] = await Promise.all([
      client.getCameraConfig(token),
      client.getAlertConfig(token)
    ]);
    setConfig(cfg);
    setMask(parseMaskSpec(cfg.motionMaskSpec));
    setAlertPublic(al);
    setNumDrafts({
      motionSensitivity: String(cfg.motionSensitivity),
      preBufferSec: String(cfg.preBufferSec),
      timelapseIntervalSec: String(cfg.timelapseIntervalSec),
      clipLingerSec: String(cfg.clipLingerSec),
      storageCapGb: String(Math.max(1, Math.round(cfg.storageCapBytes / 1024 ** 3))),
      timelapseRetentionDays: String(cfg.timelapseRetentionDays),
      eventRetentionDays: String(cfg.eventRetentionDays),
      presenceGraceSec: String(cfg.presenceGraceSec),
      alertCooldownSec: String(cfg.alertCooldownSec),
      rtspPort: String(cfg.rtspPort),
      smtpPort: String(al.smtpPort)
    });
    setAlertDraft({
      telegramEnabled: al.telegramEnabled,
      telegramBotToken: "",
      telegramChatId: al.telegramChatId,
      ntfyEnabled: al.ntfyEnabled,
      ntfyServerUrl: al.ntfyServerUrl,
      ntfyTopic: al.ntfyTopic,
      ntfyToken: "",
      smtpEnabled: al.smtpEnabled,
      smtpHost: al.smtpHost,
      smtpPort: al.smtpPort,
      smtpUser: al.smtpUser,
      smtpPassword: "",
      smtpTo: al.smtpTo,
      smtpStartTls: al.smtpStartTls
    });
  }, [client, token]);

  useEffect(() => {
    let mounted = true;
    Promise.all([refreshLiveState(), loadConfigs()])
      .then(([st]) => {
        if (mounted && st.active) {
          loadSnapshot();
        }
      })
      .catch((err) => {
        if (mounted) {
          setErrorMsg(err instanceof Error ? err.message : "Erro ao carregar Câmera Sentinela.");
        }
      });
    return () => {
      mounted = false;
    };
  }, [refreshLiveState, loadConfigs, loadSnapshot]);

  // Atualiza apenas lista viva em evento WebSocket — NUNCA sobrescreve formulários em edição
  useEffect(() => {
    if (!latestCameraEvent) return;
    setEvents((prev) => [latestCameraEvent, ...prev.filter((e) => e.id !== latestCameraEvent.id)].slice(0, 50));
    refreshLiveState().catch(() => {});
  }, [latestCameraEvent, refreshLiveState]);

  // Auto-refresh leve de snapshot e status enquanto a câmera estiver ativa e aba visível
  useEffect(() => {
    if (!status?.active || client.isDemo) return;
    const interval = window.setInterval(() => {
      if (document.hidden) return;
      loadSnapshot();
      client.getCameraStatus(token).then(setStatus).catch(() => {});
    }, 4_000);
    return () => window.clearInterval(interval);
  }, [status?.active, client, token, loadSnapshot]);

  // Encerra pintura de células mesmo se o ponteiro for solto fora do grid
  useEffect(() => {
    if (paintingMode === null) return;
    const stopPainting = () => setPaintingMode(null);
    window.addEventListener("pointerup", stopPainting);
    window.addEventListener("pointercancel", stopPainting);
    return () => {
      window.removeEventListener("pointerup", stopPainting);
      window.removeEventListener("pointercancel", stopPainting);
    };
  }, [paintingMode]);

  useEffect(() => {
    cellRefs.current.length = mask.cells.length;
  }, [mask.cells.length]);

  useEffect(() => {
    setWebhookToken(null);
  }, [token]);

  useEffect(() => {
    const dialog = dialogRef.current;
    if (!dialog) return;
    if (!("closedBy" in HTMLDialogElement.prototype)) {
      const handleBackdrop = (e: MouseEvent) => {
        if (e.target !== dialog) return;
        const rect = dialog.getBoundingClientRect();
        const inside =
          rect.top <= e.clientY &&
          e.clientY <= rect.top + rect.height &&
          rect.left <= e.clientX &&
          e.clientX <= rect.left + rect.width;
        if (!inside) dialog.close();
      };
      dialog.addEventListener("click", handleBackdrop);
      return () => dialog.removeEventListener("click", handleBackdrop);
    }
    return undefined;
  }, [playerMedia]);

  const handleToggleCamera = async () => {
    setBusy(true);
    setErrorMsg(null);
    setFeedback(null);
    try {
      const next = status?.active
        ? await client.stopCamera(token)
        : await client.startCamera(token);
      setStatus(next);
      if (next.lastError) {
        setErrorMsg(next.lastError);
      } else if (!next.cameraPermissionGranted) {
        setErrorMsg("Permissão de câmera ausente no aparelho. Conceda na tela do celular.");
      } else {
        setFeedback(next.active ? "Câmera Sentinela iniciada." : "Câmera Sentinela parada.");
      }
      if (next.active) {
        window.setTimeout(() => {
          loadSnapshot();
        }, 700);
      } else {
        setSnapshotUrl("");
      }
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : "Falha ao alternar câmera.");
    } finally {
      setBusy(false);
    }
  };

  const handleArmChange = async (mode: CameraArmMode) => {
    setErrorMsg(null);
    try {
      const st = await client.updateCameraArm(token, mode);
      setStatus(st);
      if (config) setConfig({ ...config, armMode: mode });
      setFeedback(`Modo de alarme atualizado para ${armModeLabel(mode)}.`);
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : "Falha ao alterar modo de alarme.");
    }
  };

  const toggleMaskCell = (index: number, forceValue?: boolean) => {
    setMask((prev) => {
      const nextCells = [...prev.cells];
      nextCells[index] = forceValue !== undefined ? forceValue : !nextCells[index];
      return { ...prev, cells: nextCells };
    });
  };

  const handleSaveMask = async () => {
    setBusy(true);
    setErrorMsg(null);
    try {
      const spec = encodeMaskSpec(mask.cols, mask.rows, mask.cells);
      const updated = await client.updateCameraMask(token, spec);
      setConfig(updated);
      setFeedback("Zonas ignoradas salvas e aplicadas ao vivo.");
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : "Erro ao salvar máscara.");
    } finally {
      setBusy(false);
    }
  };

  const handleSaveConfig = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!config) return;
    setBusy(true);
    setErrorMsg(null);
    try {
      const nextConfig: CameraConfig = {
        ...config,
        motionSensitivity: parseIntBounded(numDrafts.motionSensitivity, "Sensibilidade", 1, 10),
        preBufferSec: parseIntBounded(numDrafts.preBufferSec, "Pré-buffer RAM", 0, 15),
        timelapseIntervalSec: parseIntBounded(numDrafts.timelapseIntervalSec, "Intervalo timelapse", 1, 300),
        clipLingerSec: parseIntBounded(numDrafts.clipLingerSec, "Duração pós-movimento", 5, 60),
        storageCapBytes: parseIntBounded(numDrafts.storageCapGb, "Cota DVR (GB)", 1, 512) * 1024 ** 3,
        timelapseRetentionDays: parseIntBounded(numDrafts.timelapseRetentionDays, "Retenção Timelapse", 1, 90),
        eventRetentionDays: parseIntBounded(numDrafts.eventRetentionDays, "Retenção Eventos", 1, 180),
        presenceGraceSec: parseIntBounded(numDrafts.presenceGraceSec, "Carência de presença", 0, 3600),
        alertCooldownSec: parseIntBounded(numDrafts.alertCooldownSec, "Cooldown de alertas", 5, 3600),
        rtspPort: parseIntBounded(numDrafts.rtspPort, "Porta RTSP", 1024, 65535)
      };
      const updated = await client.updateCameraConfig(token, nextConfig);
      setConfig(updated);
      await refreshLiveState();
      setRevealedRtspUrl(null);
      setFeedback("Configurações da Câmera Sentinela salvas.");
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : "Erro ao salvar configurações.");
    } finally {
      setBusy(false);
    }
  };

  const handleRevealRtsp = async () => {
    setErrorMsg(null);
    try {
      const res = await client.getRtspCredentials(token);
      setRevealedRtspUrl(res.rtspUrl);
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : "Falha ao obter credenciais RTSP.");
    }
  };

  const handleRotateRtsp = async () => {
    setBusy(true);
    setErrorMsg(null);
    try {
      const res = await client.rotateRtspPassword(token);
      setRevealedRtspUrl(res.rtspUrl);
      setFeedback("Senha RTSP rotacionada; clientes anteriores foram desconectados.");
      const st = await client.getCameraStatus(token);
      setStatus(st);
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : "Falha ao rotacionar senha RTSP.");
    } finally {
      setBusy(false);
    }
  };

  const handleAddDevice = () => {
    if (!config || !newDeviceName.trim() || !newDeviceHost.trim()) return;
    setConfig({
      ...config,
      presenceDevices: [
        ...config.presenceDevices,
        { name: newDeviceName.trim(), ipOrMac: newDeviceHost.trim(), enabled: true }
      ]
    });
    setNewDeviceName("");
    setNewDeviceHost("");
  };

  const handleSaveAlerts = async (e: React.FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setErrorMsg(null);
    try {
      const smtpPort = alertDraft.smtpEnabled
        ? parseIntBounded(numDrafts.smtpPort, "Porta SMTP", 1, 65535)
        : Number(numDrafts.smtpPort) || 587;
      const pub = await client.updateAlertConfig(token, { ...alertDraft, smtpPort });
      setAlertPublic(pub);
      setAlertDraft((prev) => ({ ...prev, telegramBotToken: "", ntfyToken: "", smtpPassword: "" }));
      setFeedback("Canais de alerta salvos com segurança.");
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : "Erro ao salvar canais de alerta.");
    } finally {
      setBusy(false);
    }
  };

  const handleTestAlerts = async (channel = "all") => {
    setBusy(true);
    setErrorMsg(null);
    try {
      const res = await client.testAlert(token, channel);
      const summary = Object.entries(res.channelResults)
        .map(([k, v]) => `${k}: ${v}`)
        .join(" | ");
      if (res.ok) {
        setFeedback(`Teste enviado (${summary}).`);
      } else {
        setErrorMsg(`Falha no teste (${summary}).`);
      }
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : "Erro ao testar alertas.");
    } finally {
      setBusy(false);
    }
  };

  const handleGenerateWebhookToken = async () => {
    setBusy(true);
    setErrorMsg(null);
    try {
      const res = await client.createPresenceWebhookToken(token);
      setWebhookToken(res.ticket);
      setFeedback("Token restrito de webhook gerado (válido por 365 dias). Copie-o agora.");
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : "Erro ao gerar token de webhook.");
    } finally {
      setBusy(false);
    }
  };

  const handleRevokeWebhookTokens = async () => {
    setBusy(true);
    setErrorMsg(null);
    try {
      await client.revokePresenceWebhookTokens(token);
      setWebhookToken(null);
      setFeedback("Todos os tokens de webhook de presença foram revogados.");
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : "Erro ao revogar tokens de webhook.");
    } finally {
      setBusy(false);
    }
  };

  const openPlayer = async (kind: string, filename: string) => {
    try {
      const ticket = await client.createTicket(token, `camera:${kind}/${filename}`);
      const url = client.getCameraMediaUrlWithTicket(ticket, kind, filename, false);
      setPlayerMedia({
        kind,
        filename,
        title: filename,
        url,
        isDemo: url === "#demo-video",
        isVideo: kind !== "snapshot"
      });
      window.setTimeout(() => {
        const dlg = dialogRef.current;
        if (dlg && typeof dlg.showModal === "function" && !dlg.open) {
          dlg.showModal();
        }
      }, 0);
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : "Falha ao abrir mídia.");
    }
  };

  const triggerDownload = async (kind: string, filename: string) => {
    try {
      const ticket = await client.createTicket(token, `camera:${kind}/${filename}`);
      const url = client.getCameraMediaUrlWithTicket(ticket, kind, filename, true);
      const a = document.createElement("a");
      a.href = url;
      a.download = filename;
      document.body.appendChild(a);
      a.click();
      a.remove();
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : "Falha ao baixar arquivo.");
    }
  };

  const handleDeleteMedia = async (kind: string, filename: string) => {
    setErrorMsg(null);
    try {
      await client.deleteCameraMedia(token, kind, filename);
      setConfirmDelete(null);
      await refreshLiveState();
      setFeedback(`Arquivo ${filename} removido.`);
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : "Falha ao remover arquivo.");
    }
  };

  const filteredMedia = media.filter((m) => m.kind === mediaTab);
  const ignoredCount = mask.cells.filter(Boolean).length;
  const activeCellIdx = Math.min(focusedCellIdx, Math.max(0, mask.cells.length - 1));

  return (
    <div className="space-y-6">
      {(errorMsg || feedback) && (
        <div
          role={errorMsg ? "alert" : "status"}
          className={`rounded-xl border px-4 py-3 text-sm ${
            errorMsg
              ? "border-red-500/40 bg-red-500/10 text-red-400"
              : "border-emerald-500/40 bg-emerald-500/10 text-emerald-400"
          }`}
        >
          {errorMsg || feedback}
        </div>
      )}

      {status && !status.cameraPermissionGranted && (
        <div
          role="alert"
          className="rounded-xl border border-amber-500/40 bg-amber-500/10 px-4 py-3 text-xs text-amber-300 flex items-center gap-2"
        >
          <AlertTriangle className="w-4 h-4 shrink-0" aria-hidden="true" />
          <span>
            Permissão de câmera (CAMERA) ainda não concedida no celular. Abra o app Celpoint na tela do telefone e toque em <strong>Permitir Câmera Sentinela</strong>.
          </span>
        </div>
      )}

      {status && config?.edgeAiEnabled && !status.edgeAiModelLoaded && (
        <div className="rounded-xl border border-borderSubtle bg-surfaceAlt/60 px-4 py-2.5 text-xs text-inkMuted">
          Modelo TFLite (<code>detect.tflite</code>) não encontrado no aparelho: operando com detector adaptativo Estágio 0 (movimento + zonas ROI) sem filtro por objeto.
        </div>
      )}

      {/* Cabeçalho operacional */}
      <section className="grid grid-cols-1 md:grid-cols-4 gap-4">
        <div className="rounded-xl border border-borderSubtle bg-surface p-4 flex flex-col justify-between gap-3">
          <div className="flex items-center justify-between">
            <span className="text-xs text-inkMuted font-medium">Motor da Câmera</span>
            <Camera className="w-4 h-4 text-brand" aria-hidden="true" />
          </div>
          <div>
            <p className="text-lg font-bold">{status?.active ? "Ativa" : "Parada"}</p>
            <p className="text-xs text-inkMuted">Estado: {status?.recordingState ?? "STOPPED"}</p>
          </div>
          <button
            type="button"
            disabled={busy}
            onClick={handleToggleCamera}
            className={`inline-flex items-center justify-center gap-2 rounded-lg px-3 py-2 text-xs font-semibold ${
              status?.active
                ? "bg-red-600 text-white hover:opacity-90"
                : "bg-brand text-brandText hover:opacity-90"
            }`}
          >
            {status?.active ? <Square className="w-3.5 h-3.5" aria-hidden="true" /> : <Play className="w-3.5 h-3.5" aria-hidden="true" />}
            <span>{status?.active ? "Parar Câmera" : "Iniciar Câmera"}</span>
          </button>
        </div>

        <div className="rounded-xl border border-borderSubtle bg-surface p-4 flex flex-col justify-between gap-3">
          <div className="flex items-center justify-between">
            <span className="text-xs text-inkMuted font-medium">Modo de Alarme</span>
            {status?.armed ? (
              <ShieldAlert className="w-4 h-4 text-amber-400" aria-hidden="true" />
            ) : (
              <ShieldOff className="w-4 h-4 text-emerald-400" aria-hidden="true" />
            )}
          </div>
          <div>
            <p className="text-lg font-bold">{status?.armed ? "Armada" : "Desarmada"}</p>
            <p className="text-xs text-inkMuted truncate" title={status?.armReason}>
              {status?.armReason ?? "Carregando..."}
            </p>
          </div>
          <div className="grid grid-cols-3 gap-1" role="group" aria-label="Modo de alarme da câmera">
            {(["AUTO_PRESENCE", "ARMED", "DISARMED"] as CameraArmMode[]).map((mode) => (
              <button
                key={mode}
                type="button"
                aria-pressed={config?.armMode === mode}
                onClick={() => handleArmChange(mode)}
                className={`rounded-md px-2 py-1 text-[11px] font-semibold border ${
                  config?.armMode === mode
                    ? "bg-brand text-brandText border-brand"
                    : "border-borderSubtle text-inkMuted hover:bg-surfaceAlt"
                }`}
              >
                {mode === "AUTO_PRESENCE" ? "Auto" : mode === "ARMED" ? "Armar" : "Pausar"}
              </button>
            ))}
          </div>
        </div>

        <div className="rounded-xl border border-borderSubtle bg-surface p-4 flex flex-col justify-between gap-2">
          <div className="flex items-center justify-between">
            <span className="text-xs text-inkMuted font-medium">IA Local & Sensores</span>
            <Shield className="w-4 h-4 text-brand" aria-hidden="true" />
          </div>
          <div className="text-xs space-y-1">
            <p className="font-semibold truncate" title={status?.edgeAiBackend}>
              {status?.edgeAiBackend ?? "MotionGate"}
            </p>
            <p className="text-inkMuted">
              Luz: {status?.sensors.ambientLux != null ? `${status.sensors.ambientLux.toFixed(1)} lux` : "--"}{" "}
              {status?.sensors.lowLightActive ? "(Modo Noturno)" : ""}
            </p>
            <p className="text-inkMuted">
              Tamper: {status?.sensors.tamperTriggeredAtMs ? "Alerta recente!" : "Estável"}
            </p>
          </div>
        </div>

        <div className="rounded-xl border border-borderSubtle bg-surface p-4 flex flex-col justify-between gap-2">
          <div className="flex items-center justify-between">
            <span className="text-xs text-inkMuted font-medium">Armazenamento DVR</span>
            <HardDrive className="w-4 h-4 text-brand" aria-hidden="true" />
          </div>
          <div className="text-xs space-y-1">
            <p className="text-base font-bold">
              {status ? formatBytes(status.storageUsedBytes) : "--"}{" "}
              <span className="text-xs font-normal text-inkMuted">
                / {status ? formatBytes(status.storageCapBytes) : "--"}
              </span>
            </p>
            <p className="text-inkMuted">
              {status?.clipCount ?? 0} clipes • {status?.timelapseCount ?? 0} timelapses
            </p>
            <p className="text-inkMuted truncate" title={status?.activeStoragePath}>
              {config?.storageMode === "removable"
                ? status?.removableStorageAvailable !== false
                  ? "Cartão MicroSD"
                  : "Interno (MicroSD indisponível)"
                : "Memória Interna"}
            </p>
          </div>
        </div>
      </section>

      {/* Ao vivo + Zonas Ignoradas (ROI) */}
      <section className="grid grid-cols-1 lg:grid-cols-2 gap-6">
        <div className="rounded-xl border border-borderSubtle bg-surface p-5 space-y-4">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div>
              <h2 className="text-base font-bold">Visualização & Zonas Ignoradas (ROI)</h2>
              <p className="text-xs text-inkMuted">
                Toque, arraste ou use Enter/Espaço para ignorar áreas ({ignoredCount} ignoradas • grade {mask.cols}×{mask.rows}).
              </p>
            </div>
            <div className="flex flex-wrap items-center gap-2">
              <button
                type="button"
                onClick={loadSnapshot}
                className="inline-flex items-center gap-1.5 rounded-lg border border-borderSubtle bg-surfaceAlt px-2.5 py-1.5 text-xs font-medium"
              >
                <RefreshCw className="w-3.5 h-3.5" aria-hidden="true" />
                <span>Atualizar</span>
              </button>
              <button
                type="button"
                onClick={() => {
                  setFocusedCellIdx(0);
                  setMask((prev) =>
                    prev.cols === 16 ? resampleMask(prev, 32, 24) : resampleMask(prev, 16, 12)
                  );
                }}
                className="rounded-lg border border-borderSubtle px-2.5 py-1.5 text-xs text-inkMuted"
              >
                {mask.cols === 16 ? "Grade 32×24" : "Grade 16×12"}
              </button>
              <button
                type="button"
                onClick={() => setMask((p) => ({ ...p, cells: new Array(p.cells.length).fill(false) }))}
                className="rounded-lg border border-borderSubtle px-2.5 py-1.5 text-xs text-inkMuted"
              >
                Limpar
              </button>
              <button
                type="button"
                disabled={busy}
                onClick={handleSaveMask}
                className="inline-flex items-center gap-1.5 rounded-lg bg-brand text-brandText px-3 py-1.5 text-xs font-semibold"
              >
                <CheckCircle2 className="w-3.5 h-3.5" aria-hidden="true" />
                <span>Salvar Zonas</span>
              </button>
            </div>
          </div>

          <div className="w-full flex justify-center">
            <div
              data-testid="roi-stage"
              style={{
                aspectRatio: `${snapshotAspect.w} / ${snapshotAspect.h}`,
                width: "100%",
                maxWidth:
                  snapshotAspect.w < snapshotAspect.h
                    ? `calc(60vh * ${snapshotAspect.w / snapshotAspect.h})`
                    : undefined
              }}
              className="relative mx-auto max-w-full rounded-xl overflow-hidden border border-borderSubtle bg-black select-none touch-none"
              aria-label="Grade de zonas ignoradas sobre a câmera"
            >
              {snapshotUrl && !snapshotBroken ? (
                <img
                  src={snapshotUrl}
                  alt="Frame recente da Câmera Sentinela"
                  onLoad={(e) => {
                    const { naturalWidth, naturalHeight } = e.currentTarget;
                    if (naturalWidth > 0 && naturalHeight > 0) {
                      setSnapshotAspect({ w: naturalWidth, h: naturalHeight });
                    }
                  }}
                  onError={() => setSnapshotBroken(true)}
                  className="w-full h-full object-fill opacity-90"
                />
              ) : (
                <div className="w-full h-full flex items-center justify-center text-xs text-inkMuted px-4 text-center">
                  {status?.active
                    ? "Aguardando primeiro frame capturado..."
                    : "Inicie a câmera para visualizar o frame ao vivo"}
                </div>
              )}

              <div
                role="group"
                aria-label="Grade de zonas ignoradas"
                className="absolute inset-0 grid touch-none"
                style={{
                  gridTemplateColumns: `repeat(${mask.cols}, minmax(0, 1fr))`,
                  gridTemplateRows: `repeat(${mask.rows}, minmax(0, 1fr))`
                }}
                onPointerMove={(e) => {
                  if (paintingMode === null) return;
                  const el = document.elementFromPoint(e.clientX, e.clientY);
                  const idxAttr = el?.getAttribute("data-cell-index");
                  if (idxAttr != null) {
                    toggleMaskCell(Number(idxAttr), paintingMode);
                  }
                }}
              >
                {mask.cells.map((ignored, idx) => {
                  const row = Math.floor(idx / mask.cols) + 1;
                  const col = (idx % mask.cols) + 1;
                  return (
                    <button
                      key={idx}
                      ref={(el) => {
                        cellRefs.current[idx] = el;
                      }}
                      type="button"
                      tabIndex={idx === activeCellIdx ? 0 : -1}
                      data-cell-index={idx}
                      aria-label={`Célula ${idx} (Linha ${row}, Coluna ${col}) ${ignored ? "ignorada" : "ativa"}`}
                      aria-pressed={ignored}
                      onFocus={() => setFocusedCellIdx(idx)}
                      onKeyDown={(e) => {
                        const rowStart = Math.floor(idx / mask.cols) * mask.cols;
                        const rowEnd = rowStart + mask.cols - 1;
                        let nextIdx: number | null = null;
                        if (e.key === "ArrowRight") nextIdx = Math.min(rowEnd, idx + 1);
                        else if (e.key === "ArrowLeft") nextIdx = Math.max(rowStart, idx - 1);
                        else if (e.key === "ArrowDown") nextIdx = Math.min(mask.cells.length - 1, idx + mask.cols);
                        else if (e.key === "ArrowUp") nextIdx = Math.max(0, idx - mask.cols);
                        else if (e.key === "Home") nextIdx = e.ctrlKey ? 0 : rowStart;
                        else if (e.key === "End") nextIdx = e.ctrlKey ? mask.cells.length - 1 : rowEnd;
                        if (nextIdx !== null) {
                          e.preventDefault();
                          setFocusedCellIdx(nextIdx);
                          cellRefs.current[nextIdx]?.focus();
                        }
                      }}
                      onPointerDown={(e) => {
                        e.preventDefault();
                        const targetVal = !ignored;
                        setPaintingMode(targetVal);
                        lastPointerDownRef.current = { idx, ts: Date.now() };
                        toggleMaskCell(idx, targetVal);
                      }}
                      onClick={() => {
                        const prev = lastPointerDownRef.current;
                        if (prev && prev.idx === idx && Date.now() - prev.ts < 800) {
                          lastPointerDownRef.current = null;
                          return;
                        }
                        toggleMaskCell(idx);
                      }}
                      className={`border border-white/10 transition-colors focus-visible:outline-2 focus-visible:outline-sky-400 ${
                        ignored ? "bg-red-500/45" : "hover:bg-sky-400/20"
                      }`}
                    />
                  );
                })}
              </div>
            </div>
          </div>
        </div>

        {/* Eventos & Gravações */}
        <div className="rounded-xl border border-borderSubtle bg-surface p-5 space-y-4 flex flex-col">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <h2 className="text-base font-bold">Eventos & Gravações</h2>
            <div className="flex flex-wrap gap-1 bg-surfaceAlt rounded-lg p-1 text-xs" role="tablist" aria-label="Categorias de mídia da câmera">
              {(
                [
                  { id: "events", label: `Eventos (${events.length})` },
                  { id: "clip", label: `Clipes (${media.filter((m) => m.kind === "clip").length})` },
                  { id: "timelapse", label: `Timelapses (${media.filter((m) => m.kind === "timelapse").length})` },
                  { id: "snapshot", label: `Fotos (${media.filter((m) => m.kind === "snapshot").length})` }
                ] as const
              ).map((t) => (
                <button
                  key={t.id}
                  type="button"
                  role="tab"
                  aria-selected={mediaTab === t.id}
                  onClick={() => setMediaTab(t.id)}
                  className={`px-2.5 py-1 rounded-md font-medium ${
                    mediaTab === t.id ? "bg-brand text-brandText" : "text-inkMuted"
                  }`}
                >
                  {t.label}
                </button>
              ))}
            </div>
          </div>

          <div className="cp-scroller flex-1 max-h-80 overflow-y-auto space-y-2 pr-1">
            {mediaTab === "events" && events.length === 0 && (
              <p className="text-xs text-inkMuted py-8 text-center">Nenhum evento registrado ainda.</p>
            )}

            {mediaTab === "events" &&
              events.map((ev) => (
                <div
                  key={ev.id}
                  className="rounded-lg border border-borderSubtle bg-surfaceAlt/50 p-3 flex items-center justify-between gap-3"
                >
                  <div className="min-w-0">
                    <div className="flex items-center gap-2">
                      <span className="text-xs font-bold text-brand">{ev.type}</span>
                      <span className="text-[11px] text-inkMuted">
                        {new Date(ev.timestampMs).toLocaleString()}
                      </span>
                    </div>
                    <p className="text-xs text-ink truncate">{ev.summary}</p>
                    <p className="text-[11px] text-inkMuted">
                      {ev.durationSec > 0 ? `${ev.durationSec}s • ` : ""}
                      {ev.sizeBytes > 0 ? formatBytes(ev.sizeBytes) : ""}
                    </p>
                  </div>
                  <div className="flex items-center gap-1.5 shrink-0">
                    {ev.clipFilename && (
                      <>
                        <button
                          type="button"
                          onClick={() => openPlayer("clip", ev.clipFilename!)}
                          className="inline-flex items-center gap-1 rounded-md bg-brand text-brandText px-2.5 py-1 text-xs font-semibold"
                        >
                          <Video className="w-3.5 h-3.5" aria-hidden="true" />
                          <span>Ver clipe</span>
                        </button>
                        <button
                          type="button"
                          aria-label={`Baixar clipe ${ev.clipFilename}`}
                          onClick={() => triggerDownload("clip", ev.clipFilename!)}
                          className="rounded-md border border-borderSubtle p-1.5 text-inkMuted hover:text-ink"
                        >
                          <Download className="w-3.5 h-3.5" aria-hidden="true" />
                        </button>
                      </>
                    )}
                    {ev.snapshotFilename && (
                      <button
                        type="button"
                        onClick={() => openPlayer("snapshot", ev.snapshotFilename!)}
                        className="inline-flex items-center gap-1 rounded-md border border-borderSubtle px-2 py-1 text-xs"
                      >
                        <Eye className="w-3.5 h-3.5" aria-hidden="true" />
                        <span>Foto</span>
                      </button>
                    )}
                  </div>
                </div>
              ))}

            {mediaTab !== "events" && filteredMedia.length === 0 && (
              <p className="text-xs text-inkMuted py-8 text-center">Nenhum arquivo nesta categoria.</p>
            )}

            {mediaTab !== "events" &&
              filteredMedia.map((item) => (
                <div
                  key={`${item.kind}-${item.filename}`}
                  className="rounded-lg border border-borderSubtle bg-surfaceAlt/50 p-3 flex items-center justify-between gap-2"
                >
                  <div className="min-w-0">
                    <p className="text-xs font-semibold truncate">{item.filename}</p>
                    <p className="text-[11px] text-inkMuted">
                      {formatBytes(item.sizeBytes)} • {new Date(item.lastModifiedMs).toLocaleString()}
                    </p>
                  </div>
                  <div className="flex items-center gap-1.5 shrink-0">
                    <button
                      type="button"
                      onClick={() => openPlayer(item.kind, item.filename)}
                      className="inline-flex items-center gap-1 rounded-md bg-brand text-brandText px-2.5 py-1 text-xs font-semibold"
                    >
                      <Film className="w-3.5 h-3.5" aria-hidden="true" />
                      <span>{item.kind === "snapshot" ? "Ver" : "Reproduzir"}</span>
                    </button>
                    <button
                      type="button"
                      aria-label={`Baixar ${item.filename}`}
                      onClick={() => triggerDownload(item.kind, item.filename)}
                      className="rounded-md border border-borderSubtle p-1.5 text-inkMuted hover:text-ink"
                    >
                      <Download className="w-3.5 h-3.5" aria-hidden="true" />
                    </button>
                    {confirmDelete?.filename === item.filename ? (
                      <div className="flex items-center gap-1" role="alertdialog" aria-label="Confirmar exclusão">
                        <button
                          type="button"
                          onClick={() => handleDeleteMedia(item.kind, item.filename)}
                          className="rounded-md bg-red-600 text-white px-2 py-1 text-xs font-semibold"
                        >
                          Confirmar
                        </button>
                        <button
                          type="button"
                          onClick={() => setConfirmDelete(null)}
                          className="rounded-md border border-borderSubtle px-2 py-1 text-xs"
                        >
                          Cancelar
                        </button>
                      </div>
                    ) : (
                      <button
                        type="button"
                        aria-label={`Excluir ${item.filename}`}
                        onClick={() => setConfirmDelete({ kind: item.kind, filename: item.filename })}
                        className="rounded-md border border-borderSubtle p-1.5 text-inkMuted hover:text-red-400"
                      >
                        <Trash2 className="w-3.5 h-3.5" aria-hidden="true" />
                      </button>
                    )}
                  </div>
                </div>
              ))}
          </div>
        </div>
      </section>

      {/* Configurações DVR + Edge AI + RTSP + Presença */}
      {config && (
        <section className="grid grid-cols-1 lg:grid-cols-2 gap-6">
          <form onSubmit={handleSaveConfig} className="rounded-xl border border-borderSubtle bg-surface p-5 space-y-4">
            <h2 className="text-base font-bold">Gravação, IA Local, MicroSD & RTSP</h2>
            <div className="grid grid-cols-2 sm:grid-cols-3 gap-3 text-xs">
              <label className="space-y-1">
                <span className="text-inkMuted">Resolução</span>
                <select
                  className="cp-input"
                  value={config.resolution}
                  onChange={(e) => setConfig({ ...config, resolution: e.target.value })}
                >
                  <option value="720p">720p (leve 24/7)</option>
                  <option value="1080p">1080p (alta definição)</option>
                </select>
              </label>

              <label className="space-y-1">
                <span className="text-inkMuted">Lente</span>
                <select
                  className="cp-input"
                  value={config.cameraLens}
                  onChange={(e) => setConfig({ ...config, cameraLens: e.target.value })}
                >
                  <option value="back">Traseira</option>
                  <option value="front">Frontal</option>
                </select>
              </label>

              <label className="space-y-1">
                <span className="text-inkMuted">Sensibilidade (1–10)</span>
                <input
                  type="number"
                  min={1}
                  max={10}
                  className="cp-input"
                  value={numDrafts.motionSensitivity}
                  onChange={(e) => setNumDrafts({ ...numDrafts, motionSensitivity: e.target.value })}
                />
              </label>

              <label className="space-y-1">
                <span className="text-inkMuted">Pré-buffer RAM (s)</span>
                <input
                  type="number"
                  min={0}
                  max={15}
                  className="cp-input"
                  value={numDrafts.preBufferSec}
                  onChange={(e) => setNumDrafts({ ...numDrafts, preBufferSec: e.target.value })}
                />
              </label>

              <label className="space-y-1">
                <span className="text-inkMuted">Timelapse (seg/frame)</span>
                <input
                  type="number"
                  min={1}
                  max={300}
                  className="cp-input"
                  value={numDrafts.timelapseIntervalSec}
                  onChange={(e) => setNumDrafts({ ...numDrafts, timelapseIntervalSec: e.target.value })}
                />
              </label>

              <label className="space-y-1">
                <span className="text-inkMuted">Pós-movimento (s)</span>
                <input
                  type="number"
                  min={5}
                  max={60}
                  className="cp-input"
                  value={numDrafts.clipLingerSec}
                  onChange={(e) => setNumDrafts({ ...numDrafts, clipLingerSec: e.target.value })}
                />
              </label>

              <label className="space-y-1">
                <span className="text-inkMuted">Armazenamento</span>
                <select
                  className="cp-input"
                  value={config.storageMode}
                  onChange={(e) => setConfig({ ...config, storageMode: e.target.value })}
                >
                  <option value="internal">Memória Interna</option>
                  <option value="removable">Cartão MicroSD</option>
                </select>
              </label>

              <label className="space-y-1">
                <span className="text-inkMuted">Cota DVR (GB)</span>
                <input
                  type="number"
                  min={1}
                  max={512}
                  className="cp-input"
                  value={numDrafts.storageCapGb}
                  onChange={(e) => setNumDrafts({ ...numDrafts, storageCapGb: e.target.value })}
                />
              </label>

              <label className="space-y-1">
                <span className="text-inkMuted">Retenção Timelapse (d)</span>
                <input
                  type="number"
                  min={1}
                  max={90}
                  className="cp-input"
                  value={numDrafts.timelapseRetentionDays}
                  onChange={(e) => setNumDrafts({ ...numDrafts, timelapseRetentionDays: e.target.value })}
                />
              </label>

              <label className="space-y-1">
                <span className="text-inkMuted">Retenção Eventos (d)</span>
                <input
                  type="number"
                  min={1}
                  max={180}
                  className="cp-input"
                  value={numDrafts.eventRetentionDays}
                  onChange={(e) => setNumDrafts({ ...numDrafts, eventRetentionDays: e.target.value })}
                />
              </label>

              <label className="space-y-1">
                <span className="text-inkMuted">Carência Presença (s)</span>
                <input
                  type="number"
                  min={0}
                  max={3600}
                  className="cp-input"
                  value={numDrafts.presenceGraceSec}
                  onChange={(e) => setNumDrafts({ ...numDrafts, presenceGraceSec: e.target.value })}
                />
              </label>

              <label className="space-y-1">
                <span className="text-inkMuted">Cooldown Alertas (s)</span>
                <input
                  type="number"
                  min={5}
                  max={3600}
                  className="cp-input"
                  value={numDrafts.alertCooldownSec}
                  onChange={(e) => setNumDrafts({ ...numDrafts, alertCooldownSec: e.target.value })}
                />
              </label>
            </div>

            <div className="flex flex-wrap gap-4 text-xs pt-1">
              <label className="inline-flex items-center gap-2">
                <input
                  type="checkbox"
                  checked={config.edgeAiEnabled}
                  onChange={(e) => setConfig({ ...config, edgeAiEnabled: e.target.checked })}
                />
                <span>Filtro IA Local (Pessoa / Pet / Veículo)</span>
              </label>
              <label className="inline-flex items-center gap-2">
                <input
                  type="checkbox"
                  checked={config.nightExposureBoost}
                  onChange={(e) => setConfig({ ...config, nightExposureBoost: e.target.checked })}
                />
                <span>Ganho noturno por exposição (sem LED flash)</span>
              </label>
              <label className="inline-flex items-center gap-2">
                <input
                  type="checkbox"
                  checked={config.rtspEnabled}
                  onChange={(e) => setConfig({ ...config, rtspEnabled: e.target.checked })}
                />
                <span>Servidor RTSP embutido (VLC / NVR)</span>
              </label>
            </div>

            {config.rtspEnabled && (
              <div className="rounded-lg border border-borderSubtle bg-surfaceAlt p-3 text-xs space-y-2">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <span className="font-semibold">
                    Stream RTSP (credencial própria, isolada do Cofre)
                  </span>
                  <div className="flex flex-wrap items-center gap-1.5">
                    <button
                      type="button"
                      onClick={handleRevealRtsp}
                      className="inline-flex items-center gap-1 rounded-md border border-borderSubtle px-2.5 py-1 text-xs font-medium hover:bg-surface"
                    >
                      <KeyRound className="w-3 h-3" aria-hidden="true" />
                      <span>Revelar credencial RTSP</span>
                    </button>
                    <button
                      type="button"
                      onClick={handleRotateRtsp}
                      className="rounded-md border border-borderSubtle px-2.5 py-1 text-xs font-medium hover:bg-surface"
                    >
                      Gerar nova senha RTSP
                    </button>
                  </div>
                </div>
                <div className="flex items-center gap-2">
                  <code className="block font-mono break-all text-brand flex-1">
                    {revealedRtspUrl ??
                      status?.rtspUrl ??
                      `rtsp://celpoint@${window.location.hostname}:${numDrafts.rtspPort || config.rtspPort}/live`}
                  </code>
                  <label className="w-24 shrink-0">
                    <span className="visually-hidden">Porta RTSP</span>
                    <input
                      type="number"
                      aria-label="Porta RTSP"
                      min={1024}
                      max={65535}
                      className="cp-input text-xs py-1"
                      value={numDrafts.rtspPort}
                      onChange={(e) => setNumDrafts({ ...numDrafts, rtspPort: e.target.value })}
                    />
                  </label>
                </div>
                {!status?.active && (
                  <p className="text-[11px] text-inkMuted">
                    O servidor RTSP é iniciado automaticamente quando a câmera estiver Ativa.
                  </p>
                )}
              </div>
            )}

            <div className="border-t border-borderSubtle pt-3 space-y-2">
              <div className="flex items-center justify-between">
                <span className="text-xs font-semibold flex items-center gap-1.5">
                  <Wifi className="w-3.5 h-3.5 text-brand" aria-hidden="true" />
                  <span>Dispositivos para Auto-Armar/Desarmar na LAN</span>
                </span>
                <span className="text-[11px] text-inkMuted">IP fixo no roteador é o ideal</span>
              </div>
              <div className="flex flex-wrap gap-2 text-xs">
                <label className="flex-1 min-w-[140px]">
                  <span className="visually-hidden">Nome do dispositivo</span>
                  <input
                    type="text"
                    aria-label="Nome do dispositivo na LAN"
                    placeholder="Nome (ex: Celular João)"
                    className="cp-input w-full"
                    value={newDeviceName}
                    onChange={(e) => setNewDeviceName(e.target.value)}
                  />
                </label>
                <label className="flex-1 min-w-[140px]">
                  <span className="visually-hidden">IP LAN ou MAC</span>
                  <input
                    type="text"
                    aria-label="IP LAN ou endereço MAC"
                    placeholder="IP LAN ou MAC (requer Root p/ MAC)"
                    className="cp-input w-full"
                    value={newDeviceHost}
                    onChange={(e) => setNewDeviceHost(e.target.value)}
                  />
                </label>
                <button
                  type="button"
                  onClick={handleAddDevice}
                  className="inline-flex items-center gap-1 rounded-lg border border-borderSubtle bg-surfaceAlt px-3 py-2 text-xs font-semibold"
                >
                  <Plus className="w-3.5 h-3.5" aria-hidden="true" />
                  <span>Adicionar</span>
                </button>
              </div>
              <div className="flex flex-wrap gap-2">
                {config.presenceDevices.map((d, i) => (
                  <span
                    key={`${d.name}-${i}`}
                    className="inline-flex items-center gap-1.5 rounded-full border border-borderSubtle bg-surfaceAlt px-2.5 py-1 text-xs"
                  >
                    <span>
                      {d.name} ({d.ipOrMac})
                    </span>
                    <button
                      type="button"
                      aria-label={`Remover ${d.name}`}
                      onClick={() =>
                        setConfig({
                          ...config,
                          presenceDevices: config.presenceDevices.filter((_, idx) => idx !== i)
                        })
                      }
                      className="text-inkMuted hover:text-red-400"
                    >
                      <X className="w-3 h-3" />
                    </button>
                  </span>
                ))}
              </div>
              <div className="pt-2 border-t border-borderSubtle space-y-2">
                <div className="flex flex-wrap items-center gap-2">
                  <button
                    type="button"
                    disabled={busy}
                    onClick={handleGenerateWebhookToken}
                    className="inline-flex items-center gap-1.5 rounded-lg border border-borderSubtle bg-surfaceAlt px-3 py-1.5 text-xs font-semibold"
                  >
                    <KeyRound className="w-3.5 h-3.5" aria-hidden="true" />
                    <span>Gerar Token Webhook</span>
                  </button>
                  <button
                    type="button"
                    disabled={busy}
                    onClick={handleRevokeWebhookTokens}
                    className="inline-flex items-center gap-1.5 rounded-lg border border-red-500/40 bg-red-500/10 px-3 py-1.5 text-xs font-semibold text-red-400"
                  >
                    <span>Revogar Tokens Webhook</span>
                  </button>
                </div>
                {webhookToken && (
                  <div className="rounded-lg border border-amber-500/40 bg-amber-500/10 p-2 text-xs space-y-1">
                    <div className="flex items-center justify-between gap-2">
                      <p className="font-semibold text-amber-300">
                        Token restrito (escopo presence:webhook — use em Authorization: Bearer):
                      </p>
                      <button
                        type="button"
                        onClick={() => {
                          navigator.clipboard?.writeText(webhookToken).catch(() => {});
                          setFeedback("Token de webhook copiado.");
                        }}
                        className="shrink-0 rounded-md border border-amber-400/50 px-2 py-0.5 text-[11px] font-semibold text-amber-200 hover:bg-amber-500/20"
                      >
                        Copiar
                      </button>
                    </div>
                    <code className="block break-all select-all font-mono text-[11px]">{webhookToken}</code>
                  </div>
                )}
              </div>
            </div>

            <button
              type="submit"
              disabled={busy}
              className="rounded-lg bg-brand text-brandText px-4 py-2 text-xs font-semibold"
            >
              Salvar Configurações da Câmera
            </button>
          </form>

          {/* Canais de Alerta (Telegram, ntfy, SMTP) */}
          <form onSubmit={handleSaveAlerts} className="rounded-xl border border-borderSubtle bg-surface p-5 space-y-4">
            <div className="flex items-center justify-between">
              <h2 className="text-base font-bold flex items-center gap-2">
                <Bell className="w-4 h-4 text-brand" aria-hidden="true" />
                <span>Alertas Instantâneos com Foto</span>
              </h2>
              <button
                type="button"
                disabled={busy}
                onClick={() => handleTestAlerts("all")}
                className="rounded-lg border border-borderSubtle bg-surfaceAlt px-3 py-1.5 text-xs font-semibold"
              >
                Testar Canais
              </button>
            </div>

            {/* Telegram */}
            <fieldset className="rounded-lg border border-borderSubtle p-3 space-y-2 text-xs">
              <legend className="px-1 font-semibold">Telegram Bot API</legend>
              <label className="inline-flex items-center gap-2 font-medium">
                <input
                  type="checkbox"
                  checked={alertDraft.telegramEnabled}
                  onChange={(e) => setAlertDraft({ ...alertDraft, telegramEnabled: e.target.checked })}
                />
                <span>Ativar notificações via Telegram</span>
              </label>
              <div className="grid grid-cols-1 sm:grid-cols-2 gap-2">
                <label className="space-y-1">
                  <span className="text-inkMuted">Bot Token</span>
                  <input
                    type="password"
                    aria-label="Bot Token do Telegram"
                    placeholder={
                      alertPublic?.hasTelegramBotToken
                        ? "Token já salvo (deixe vazio p/ manter)"
                        : "123456:ABC..."
                    }
                    className="cp-input"
                    value={alertDraft.telegramBotToken}
                    onChange={(e) => setAlertDraft({ ...alertDraft, telegramBotToken: e.target.value })}
                  />
                </label>
                <label className="space-y-1">
                  <span className="text-inkMuted">Chat ID</span>
                  <input
                    type="text"
                    aria-label="Chat ID do Telegram"
                    placeholder="Ex: 987654321"
                    className="cp-input"
                    value={alertDraft.telegramChatId}
                    onChange={(e) => setAlertDraft({ ...alertDraft, telegramChatId: e.target.value })}
                  />
                </label>
              </div>
            </fieldset>

            {/* ntfy */}
            <fieldset className="rounded-lg border border-borderSubtle p-3 space-y-2 text-xs">
              <legend className="px-1 font-semibold">ntfy Push</legend>
              <label className="inline-flex items-center gap-2 font-medium">
                <input
                  type="checkbox"
                  checked={alertDraft.ntfyEnabled}
                  onChange={(e) => setAlertDraft({ ...alertDraft, ntfyEnabled: e.target.checked })}
                />
                <span>Ativar push ntfy (sem Google Play Services)</span>
              </label>
              <div className="grid grid-cols-1 sm:grid-cols-3 gap-2">
                <label className="space-y-1">
                  <span className="text-inkMuted">Servidor ntfy</span>
                  <input
                    type="url"
                    aria-label="URL do servidor ntfy"
                    placeholder="https://ntfy.sh"
                    className="cp-input"
                    value={alertDraft.ntfyServerUrl}
                    onChange={(e) => setAlertDraft({ ...alertDraft, ntfyServerUrl: e.target.value })}
                  />
                </label>
                <label className="space-y-1">
                  <span className="text-inkMuted">Tópico</span>
                  <input
                    type="text"
                    aria-label="Tópico secreto ntfy"
                    placeholder="Tópico secreto"
                    className="cp-input"
                    value={alertDraft.ntfyTopic}
                    onChange={(e) => setAlertDraft({ ...alertDraft, ntfyTopic: e.target.value })}
                  />
                </label>
                <label className="space-y-1">
                  <span className="text-inkMuted">Token Bearer</span>
                  <input
                    type="password"
                    aria-label="Token Bearer do ntfy"
                    placeholder={alertPublic?.hasNtfyToken ? "Bearer já salvo" : "Opcional"}
                    className="cp-input"
                    value={alertDraft.ntfyToken}
                    onChange={(e) => setAlertDraft({ ...alertDraft, ntfyToken: e.target.value })}
                  />
                </label>
              </div>
            </fieldset>

            {/* SMTP */}
            <fieldset className="rounded-lg border border-borderSubtle p-3 space-y-2 text-xs">
              <legend className="px-1 font-semibold">E-mail SMTP (TLS / STARTTLS)</legend>
              <label className="inline-flex items-center gap-2 font-medium">
                <input
                  type="checkbox"
                  checked={alertDraft.smtpEnabled}
                  onChange={(e) => setAlertDraft({ ...alertDraft, smtpEnabled: e.target.checked })}
                />
                <span>Ativar alertas por E-mail SMTP</span>
              </label>
              <div className="grid grid-cols-1 sm:grid-cols-2 gap-2">
                <label className="space-y-1">
                  <span className="text-inkMuted">Host SMTP</span>
                  <input
                    type="text"
                    aria-label="Host do servidor SMTP"
                    placeholder="Ex: smtp.gmail.com"
                    className="cp-input"
                    value={alertDraft.smtpHost}
                    onChange={(e) => setAlertDraft({ ...alertDraft, smtpHost: e.target.value })}
                  />
                </label>
                <label className="space-y-1">
                  <span className="text-inkMuted">Porta SMTP</span>
                  <input
                    type="number"
                    aria-label="Porta do servidor SMTP"
                    min={1}
                    max={65535}
                    placeholder="587 ou 465"
                    className="cp-input"
                    value={numDrafts.smtpPort}
                    onChange={(e) => setNumDrafts({ ...numDrafts, smtpPort: e.target.value })}
                  />
                </label>
                <label className="space-y-1">
                  <span className="text-inkMuted">Usuário SMTP</span>
                  <input
                    type="text"
                    aria-label="Usuário SMTP"
                    placeholder="usuario@exemplo.com ou apikey"
                    className="cp-input"
                    value={alertDraft.smtpUser}
                    onChange={(e) => setAlertDraft({ ...alertDraft, smtpUser: e.target.value })}
                  />
                </label>
                <label className="space-y-1">
                  <span className="text-inkMuted">Senha SMTP</span>
                  <input
                    type="password"
                    aria-label="Senha SMTP"
                    placeholder={alertPublic?.hasSmtpPassword ? "Senha SMTP salva" : "App Password"}
                    className="cp-input"
                    value={alertDraft.smtpPassword}
                    onChange={(e) => setAlertDraft({ ...alertDraft, smtpPassword: e.target.value })}
                  />
                </label>
                <label className="space-y-1 sm:col-span-2">
                  <span className="text-inkMuted">Destinatário</span>
                  <input
                    type="email"
                    aria-label="E-mail destinatário dos alertas"
                    placeholder="destino@exemplo.com"
                    className="cp-input"
                    value={alertDraft.smtpTo}
                    onChange={(e) => setAlertDraft({ ...alertDraft, smtpTo: e.target.value })}
                  />
                </label>
                <label className="inline-flex items-center gap-2 font-medium sm:col-span-2">
                  <input
                    type="checkbox"
                    aria-label="Usar STARTTLS no SMTP"
                    checked={alertDraft.smtpStartTls}
                    onChange={(e) => setAlertDraft({ ...alertDraft, smtpStartTls: e.target.checked })}
                  />
                  <span>Usar STARTTLS (porta 587)</span>
                </label>
              </div>
            </fieldset>

            <button
              type="submit"
              disabled={busy}
              className="rounded-lg bg-brand text-brandText px-4 py-2 text-xs font-semibold"
            >
              Salvar Canais de Alerta
            </button>
          </form>
        </section>
      )}

      {/* Dialog de reprodução de mídia */}
      <dialog
        ref={dialogRef}
        {...({ closedby: "any" } as Record<string, string>)}
        aria-labelledby={dialogTitleId}
        className="cp-dialog"
        onClose={() => setPlayerMedia(null)}
      >
        {playerMedia && (
          <div className="p-5 space-y-4">
            <div className="flex items-center justify-between gap-2">
              <h3 id={dialogTitleId} className="text-sm font-bold truncate">
                {playerMedia.title}
              </h3>
              <div className="flex items-center gap-2 shrink-0">
                {!playerMedia.isDemo && (
                  <button
                    type="button"
                    onClick={() => triggerDownload(playerMedia.kind, playerMedia.filename)}
                    className="inline-flex items-center gap-1 rounded-lg border border-borderSubtle px-2.5 py-1.5 text-xs font-medium"
                  >
                    <Download className="w-3.5 h-3.5" aria-hidden="true" />
                    <span>Baixar</span>
                  </button>
                )}
                <button
                  type="button"
                  aria-label="Fechar reprodutor"
                  onClick={() => dialogRef.current?.close()}
                  className="rounded-lg border border-borderSubtle p-1.5"
                >
                  <X className="w-4 h-4" />
                </button>
              </div>
            </div>
            {playerMedia.url === "#demo-video" ? (
              <p className="text-xs text-inkMuted py-8 text-center">
                No Modo Demo os clipes MP4 são simulados. No aparelho real, o stream abre aqui com Seek (HTTP Range 206).
              </p>
            ) : playerMedia.isVideo ? (
              <video
                controls
                autoPlay
                playsInline
                className="w-full max-h-[70vh] rounded-lg bg-black"
                src={playerMedia.url}
              />
            ) : (
              <img
                alt={playerMedia.title}
                className="w-full max-h-[70vh] object-contain rounded-lg bg-black"
                src={playerMedia.url}
              />
            )}
          </div>
        )}
      </dialog>
    </div>
  );
};
