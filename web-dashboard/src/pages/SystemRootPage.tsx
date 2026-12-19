import React, { useEffect, useId, useState } from "react";
import {
  BatteryCharging,
  Cpu,
  Download,
  HardDrive,
  RefreshCw,
  Shield,
  Terminal,
  Thermometer,
  Wifi
} from "lucide-react";
import {
  CelpointClient,
  ChargePolicyConfig,
  LogEntry,
  SystemTelemetrySnapshot,
  validateChargePolicy
} from "../api/celpointClient";
import { formatBytes } from "../utils/format";

interface SystemRootPageProps {
  client: CelpointClient;
  token: string;
  telemetry: SystemTelemetrySnapshot | null;
  logs: LogEntry[];
  onTelemetryUpdated: (snap: SystemTelemetrySnapshot) => void;
}

function formatUptime(seconds: number): string {
  const h = Math.floor(seconds / 3600);
  const m = Math.floor((seconds % 3600) / 60);
  const s = seconds % 60;
  return `${h}h ${m}m ${s}s`;
}

export const SystemRootPage: React.FC<SystemRootPageProps> = ({
  client,
  token,
  telemetry,
  logs,
  onTelemetryUpdated
}) => {
  const [policy, setPolicy] = useState<ChargePolicyConfig>(
    telemetry?.chargePolicy ?? { enabled: true, minPercent: 40, maxPercent: 60 }
  );
  const [savingPolicy, setSavingPolicy] = useState(false);
  const [probingRoot, setProbingRoot] = useState(false);
  const [probeFeedback, setProbeFeedback] = useState<string | null>(null);
  const [policyFeedback, setPolicyFeedback] = useState<{ ok: boolean; msg: string } | null>(null);
  const [logFilter, setLogFilter] = useState<string>("ALL");

  const enabledId = useId();
  const minId = useId();
  const maxId = useId();

  useEffect(() => {
    if (telemetry?.chargePolicy) {
      setPolicy(telemetry.chargePolicy);
    }
  }, [
    telemetry?.chargePolicy.enabled,
    telemetry?.chargePolicy.minPercent,
    telemetry?.chargePolicy.maxPercent
  ]);

  const handleSavePolicy = async (e: React.FormEvent) => {
    e.preventDefault();
    const validationErr = validateChargePolicy(policy);
    if (validationErr) {
      setPolicyFeedback({ ok: false, msg: validationErr });
      return;
    }
    setSavingPolicy(true);
    setPolicyFeedback(null);
    try {
      const updated = await client.updateChargePolicy(token, policy);
      setPolicy(updated);
      if (telemetry) {
        onTelemetryUpdated({ ...telemetry, chargePolicy: updated });
      }
      const hasDriver = Boolean(telemetry?.rootStatus.rootAvailable && telemetry?.rootStatus.detectedDriver);
      setPolicyFeedback({
        ok: true,
        msg: hasDriver
          ? "Política de carga salva e aplicada."
          : "Política salva (sem driver Root compatível ativo para pausar carga neste aparelho)."
      });
    } catch (err) {
      setPolicyFeedback({
        ok: false,
        msg: err instanceof Error ? err.message : "Erro ao salvar política."
      });
    } finally {
      setSavingPolicy(false);
    }
  };

  const handleProbeRoot = async () => {
    setProbingRoot(true);
    setProbeFeedback(null);
    try {
      const rootStatus = await client.probeRoot(token);
      if (telemetry) {
        onTelemetryUpdated({ ...telemetry, rootStatus });
      }
      setProbeFeedback(
        rootStatus.rootAvailable
          ? rootStatus.detectedDriver
            ? `Driver detectado: ${rootStatus.detectedDriver}`
            : "Root ativo, mas nenhum nó sysfs de carga foi encontrado (considere instalar o módulo ACC no Magisk)."
          : "Root não concedido ao aplicativo."
      );
    } catch (err) {
      setProbeFeedback(err instanceof Error ? err.message : "Falha ao sondar drivers Root.");
    } finally {
      setProbingRoot(false);
    }
  };

  const filteredLogs = logs.filter((entry) => logFilter === "ALL" || entry.level === logFilter);

  const chargeBadge =
    telemetry?.battery.chargeState === "PAUSED_BY_POLICY"
      ? "Pausado por política (Proteção 24/7)"
      : telemetry?.battery.chargeState === "ON_BATTERY_UPS"
        ? "Modo Nobreak (Sem tomada)"
        : telemetry?.battery.chargeState === "UNSUPPORTED"
          ? "Sem controle Root de carga"
          : "Carregando";

  const thermalTone =
    telemetry?.thermalLevel === "CRITICAL"
      ? "text-red-500 border-red-500/40 bg-red-500/10"
      : telemetry?.thermalLevel === "THROTTLE"
        ? "text-amber-500 border-amber-500/40 bg-amber-500/10"
        : "text-emerald-500 border-emerald-500/40 bg-emerald-500/10";

  const logFilterLabels: { id: string; label: string }[] = [
    { id: "ALL", label: "Todos" },
    { id: "INFO", label: "Info" },
    { id: "WARN", label: "Aviso" },
    { id: "ERROR", label: "Erro" }
  ];

  return (
    <div className="space-y-6">
      <div className="grid grid-cols-1 md:grid-cols-2 xl:grid-cols-4 gap-4">
        <div className="rounded-xl border border-borderSubtle bg-surface p-4">
          <div className="flex items-center justify-between text-inkMuted text-sm mb-2">
            <span>Bateria & Nobreak</span>
            <BatteryCharging className="w-4 h-4 text-brand" aria-hidden="true" />
          </div>
          <div className="text-2xl font-bold">
            {telemetry ? `${telemetry.battery.levelPercent}%` : "--"}
          </div>
          <p className="text-xs text-inkMuted mt-1">{chargeBadge}</p>
          <p className="text-xs text-inkMuted mt-0.5">
            {telemetry ? `${telemetry.battery.voltageMv} mV` : ""}
          </p>
        </div>

        <div className="rounded-xl border border-borderSubtle bg-surface p-4">
          <div className="flex items-center justify-between text-inkMuted text-sm mb-2">
            <span>Estado Térmico</span>
            <Thermometer className="w-4 h-4 text-brand" aria-hidden="true" />
          </div>
          <div className="text-2xl font-bold">
            {telemetry ? `${telemetry.battery.temperatureC.toFixed(1)} °C` : "--"}
          </div>
          <span
            className={`inline-block mt-2 text-xs font-semibold px-2 py-0.5 rounded-full border ${thermalTone}`}
          >
            {telemetry?.thermalLevel ?? "NORMAL"}
          </span>
          <p className="text-[11px] text-inkMuted mt-1">
            Acima de 46 °C (CRITICAL), o carregamento é pausado automaticamente.
          </p>
        </div>

        <div className="rounded-xl border border-borderSubtle bg-surface p-4">
          <div className="flex items-center justify-between text-inkMuted text-sm mb-2">
            <span>Root & Driver Sysfs</span>
            <Shield className="w-4 h-4 text-brand" aria-hidden="true" />
          </div>
          <div className="text-lg font-bold">
            {telemetry?.rootStatus.rootAvailable ? "Root Ativo" : "Sem Root"}
          </div>
          <p className="text-xs text-inkMuted mt-1">
            Driver: {telemetry?.rootStatus.detectedDriver ?? "não detectado"}
          </p>
          <button
            type="button"
            onClick={handleProbeRoot}
            disabled={probingRoot}
            className="mt-2 inline-flex items-center gap-1.5 text-xs font-medium text-brand hover:underline"
          >
            <RefreshCw className={`w-3.5 h-3.5 ${probingRoot ? "animate-spin" : ""}`} />
            <span>{probingRoot ? "Sondando..." : "Sondar Drivers Root"}</span>
          </button>
          {probeFeedback && <p className="text-[11px] text-inkMuted mt-1">{probeFeedback}</p>}
        </div>

        <div className="rounded-xl border border-borderSubtle bg-surface p-4">
          <div className="flex items-center justify-between text-inkMuted text-sm mb-2">
            <span>Rede Local & RAM</span>
            <Wifi className="w-4 h-4 text-brand" aria-hidden="true" />
          </div>
          <div className="text-lg font-bold font-mono">
            {telemetry ? `${telemetry.lanIp}:${telemetry.httpsPort}` : "--"}
          </div>
          <p className="text-xs text-inkMuted mt-1">
            {telemetry
              ? `${telemetry.hostname} • Tempo ativo ${formatUptime(telemetry.uptimeSeconds)}`
              : ""}
          </p>
          <p className="text-xs text-inkMuted mt-0.5 flex items-center gap-1">
            <Cpu className="w-3.5 h-3.5" aria-hidden="true" />
            {telemetry ? `RAM ${telemetry.memoryUsedMb}/${telemetry.memoryTotalMb} MB` : ""}
          </p>
        </div>
      </div>

      <div className="grid grid-cols-1 lg:grid-cols-2 gap-6">
        <form
          onSubmit={handleSavePolicy}
          className="rounded-xl border border-borderSubtle bg-surface p-5 space-y-4"
        >
          <div>
            <h2 className="text-base font-semibold">Proteção de Bateria 24/7 (Histerese Root)</h2>
            <p className="text-xs text-inkMuted mt-0.5">
              Mantém a bateria longe de 100% para evitar inchaço quando ligada na tomada o ano todo.
            </p>
          </div>

          <label htmlFor={enabledId} className="inline-flex items-center gap-2.5 cursor-pointer">
            <input
              id={enabledId}
              type="checkbox"
              checked={policy.enabled}
              onChange={(e) => setPolicy({ ...policy, enabled: e.target.checked })}
              className="w-4 h-4"
            />
            <span className="text-sm font-medium">Ativar trava automática de carga</span>
          </label>

          <div className="grid grid-cols-1 sm:grid-cols-2 gap-4">
            <div>
              <label htmlFor={minId} className="block text-xs font-medium text-inkMuted mb-1">
                Retomar carga em ({policy.minPercent}%)
              </label>
              <input
                id={minId}
                type="number"
                min={20}
                max={90}
                value={policy.minPercent}
                onChange={(e) =>
                  setPolicy({ ...policy, minPercent: Number(e.target.value) || 20 })
                }
                className="cp-input"
              />
            </div>

            <div>
              <label htmlFor={maxId} className="block text-xs font-medium text-inkMuted mb-1">
                Pausar carga em ({policy.maxPercent}%)
              </label>
              <input
                id={maxId}
                type="number"
                min={25}
                max={95}
                value={policy.maxPercent}
                onChange={(e) =>
                  setPolicy({ ...policy, maxPercent: Number(e.target.value) || 60 })
                }
                className="cp-input"
              />
            </div>
          </div>

          {policyFeedback && (
            <p
              role="status"
              className={`text-sm ${policyFeedback.ok ? "text-emerald-500" : "text-red-500"}`}
            >
              {policyFeedback.msg}
            </p>
          )}

          <button
            type="submit"
            disabled={savingPolicy}
            className="rounded-lg bg-brand text-brandText font-semibold px-4 py-2 text-sm hover:opacity-90 disabled:opacity-60"
          >
            {savingPolicy ? "Salvando..." : "Salvar Política de Carga"}
          </button>
        </form>

        <div className="rounded-xl border border-borderSubtle bg-surface p-5 space-y-4">
          <div>
            <h2 className="text-base font-semibold">Armazenamento & Certificado HTTPS Local</h2>
            <p className="text-xs text-inkMuted mt-0.5">
              Necessário para acessar o painel e montar o Mini-Drive no Windows Explorer sem avisos de TLS.
            </p>
          </div>

          <div className="space-y-2">
            {telemetry?.storageVolumes.map((vol) => {
              const usedPct =
                vol.totalBytes > 0
                  ? Math.round(((vol.totalBytes - vol.freeBytes) / vol.totalBytes) * 100)
                  : 0;
              return (
                <div key={vol.path} className="rounded-lg bg-surfaceAlt p-3 text-sm">
                  <div className="flex items-center justify-between font-medium">
                    <span className="inline-flex items-center gap-1.5">
                      <HardDrive className="w-4 h-4 text-brand" aria-hidden="true" />
                      {vol.name}
                    </span>
                    <span className="text-xs text-inkMuted">
                      {formatBytes(vol.freeBytes)} livres de {formatBytes(vol.totalBytes)}
                    </span>
                  </div>
                  <progress max={100} value={usedPct} className="w-full h-2 mt-2" />
                </div>
              );
            })}
          </div>

          <div className="pt-1 flex flex-wrap items-center justify-between gap-3">
            <span className="text-xs text-inkMuted">
              Aparelho: {telemetry ? `${telemetry.deviceModel} (Android ${telemetry.androidVersion})` : "--"}
            </span>
            <a
              href={client.getCaCertUrl()}
              download="celpoint-ca.crt"
              className="inline-flex items-center gap-2 rounded-lg border border-borderSubtle bg-surfaceAlt px-3.5 py-2 text-xs font-semibold hover:opacity-90"
            >
              <Download className="w-4 h-4 text-brand" aria-hidden="true" />
              <span>Baixar Certificado CA (celpoint-ca.crt)</span>
            </a>
          </div>
        </div>
      </div>

      <div className="rounded-xl border border-borderSubtle bg-surface p-5">
        <div className="flex flex-wrap items-center justify-between gap-3 mb-3">
          <h2 className="text-base font-semibold inline-flex items-center gap-2">
            <Terminal className="w-4 h-4 text-brand" aria-hidden="true" />
            <span>Logs do Núcleo ao Vivo</span>
          </h2>
          <div className="flex items-center gap-1.5 text-xs">
            {logFilterLabels.map((lvl) => (
              <button
                key={lvl.id}
                type="button"
                onClick={() => setLogFilter(lvl.id)}
                className={`px-2.5 py-1 rounded-md border ${
                  logFilter === lvl.id
                    ? "bg-brand text-brandText border-transparent font-semibold"
                    : "border-borderSubtle bg-surfaceAlt text-inkMuted"
                }`}
              >
                {lvl.label}
              </button>
            ))}
          </div>
        </div>

        <div className="cp-scroller max-h-64 overflow-y-auto rounded-lg bg-canvas border border-borderSubtle p-3 font-mono text-xs space-y-1.5">
          {filteredLogs.length === 0 ? (
            <p className="text-inkMuted">Nenhum log registrado ainda.</p>
          ) : (
            filteredLogs.map((entry, idx) => (
              <div key={`${entry.timestampMs}-${idx}`} className="flex gap-2">
                <span className="text-inkMuted shrink-0">
                  {new Date(entry.timestampMs).toLocaleTimeString()}
                </span>
                <span
                  className={`shrink-0 font-semibold ${
                    entry.level === "ERROR"
                      ? "text-red-500"
                      : entry.level === "WARN"
                        ? "text-amber-500"
                        : "text-brand"
                  }`}
                >
                  [{entry.level}]
                </span>
                <span className="text-inkMuted shrink-0">[{entry.tag}]</span>
                <span>{entry.message}</span>
              </div>
            ))
          )}
        </div>
      </div>
    </div>
  );
};
