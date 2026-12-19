import React, { useEffect, useState } from "react";
import { Camera, Cpu, FolderLock, LogOut, Mic, Radio } from "lucide-react";
import {
  CameraEventRecord,
  CelpointClient,
  HttpCelpointClient,
  LogEntry,
  SystemTelemetrySnapshot
} from "./api/celpointClient";
import { AuthScreen } from "./components/AuthScreen";
import { CameraSentinelPage } from "./pages/CameraSentinelPage";
import { SystemRootPage } from "./pages/SystemRootPage";
import { VaultDrivePage } from "./pages/VaultDrivePage";

type TabId = "system" | "vault" | "camera" | "voice";

const TOKEN_KEY = "celpoint_auth_token";

export const App: React.FC = () => {
  const [client, setClient] = useState<CelpointClient>(() => new HttpCelpointClient());
  const [token, setToken] = useState<string | null>(() => sessionStorage.getItem(TOKEN_KEY));
  const [initialized, setInitialized] = useState<boolean>(true);
  const [authenticated, setAuthenticated] = useState<boolean>(false);
  const [serverUnavailable, setServerUnavailable] = useState<boolean>(false);
  const [loadingAuth, setLoadingAuth] = useState<boolean>(true);

  const [activeTab, setActiveTab] = useState<TabId>("system");
  const [telemetry, setTelemetry] = useState<SystemTelemetrySnapshot | null>(null);
  const [logs, setLogs] = useState<LogEntry[]>([]);
  const [latestCameraEvent, setLatestCameraEvent] = useState<CameraEventRecord | null>(null);

  useEffect(() => {
    let active = true;
    const checkAuth = async () => {
      setLoadingAuth(true);
      try {
        const status = await client.getAuthStatus(token);
        if (!active) return;
        setInitialized(status.initialized);
        setAuthenticated(status.authenticated || client.isDemo);
        setServerUnavailable(false);
      } catch {
        if (!active) return;
        setServerUnavailable(true);
        setAuthenticated(false);
      } finally {
        if (active) setLoadingAuth(false);
      }
    };
    checkAuth();
    return () => {
      active = false;
    };
  }, [client, token]);

  useEffect(() => {
    if (!authenticated) return;
    const activeToken = token ?? "demo-token";
    let cancelled = false;

    Promise.all([client.getTelemetry(activeToken), client.getLogs(activeToken, 100)])
      .then(([snap, recentLogs]) => {
        if (cancelled) return;
        setTelemetry(snap);
        setLogs(recentLogs);
      })
      .catch(() => {
        // Handled by WebSocket retry
      });

    const sub = client.subscribeTelemetry(
      activeToken,
      (snap) => {
        if (!cancelled) setTelemetry(snap);
      },
      (entry) => {
        if (!cancelled) {
          setLogs((prev) => [entry, ...prev].slice(0, 200));
        }
      },
      (ev) => {
        if (!cancelled) {
          setLatestCameraEvent(ev);
        }
      }
    );

    return () => {
      cancelled = true;
      sub.close();
    };
  }, [authenticated, client, token]);

  const handleAuthenticate = async (password: string) => {
    const newToken = initialized
      ? await client.login(password)
      : await client.setupPassword(password);
    sessionStorage.setItem(TOKEN_KEY, newToken);
    setToken(newToken);
    setInitialized(true);
    setAuthenticated(true);
  };

  const handleEnterDemo = async () => {
    const { DemoCelpointClient } = await import("./api/demoClient");
    setClient(new DemoCelpointClient());
    setToken("demo-token");
    setAuthenticated(true);
  };

  const handleLogout = async () => {
    if (token && !client.isDemo) {
      await client.logout(token).catch(() => {});
    }
    sessionStorage.removeItem(TOKEN_KEY);
    setToken(null);
    setClient(new HttpCelpointClient());
    setAuthenticated(false);
    setTelemetry(null);
    setLogs([]);
  };

  if (loadingAuth) {
    return (
      <div className="min-h-screen flex items-center justify-center bg-canvas text-inkMuted text-sm">
        Conectando ao Celpoint...
      </div>
    );
  }

  if (!authenticated) {
    return (
      <AuthScreen
        initialized={initialized}
        serverUnavailable={serverUnavailable}
        onAuthenticate={handleAuthenticate}
        onEnterDemo={handleEnterDemo}
      />
    );
  }

  const tabs: { id: TabId; label: string; icon: React.ReactNode; badge?: string }[] = [
    { id: "system", label: "Sistema & Root", icon: <Cpu className="w-4 h-4" /> },
    { id: "vault", label: "Mini-Drive Cofre", icon: <FolderLock className="w-4 h-4" /> },
    { id: "camera", label: "Câmera & IA", icon: <Camera className="w-4 h-4" /> },
    { id: "voice", label: "Voz & Integrações", icon: <Mic className="w-4 h-4" />, badge: "Roadmap" }
  ];

  return (
    <div className="min-h-screen bg-canvas text-ink">
      <header className="border-b border-borderSubtle bg-surface">
        <div className="max-w-7xl mx-auto px-4 py-3 flex flex-wrap items-center justify-between gap-3">
          <div className="flex items-center gap-3">
            <Radio className="w-5 h-5 text-brand" aria-hidden="true" />
            <div>
              <div className="flex items-center gap-2">
                <span className="font-bold tracking-tight">Celpoint Hub</span>
                {client.isDemo && (
                  <span className="text-xs px-2 py-0.5 rounded-full bg-amber-500/15 text-amber-500 border border-amber-500/30">
                    Modo Demo
                  </span>
                )}
              </div>
              <p className="text-xs text-inkMuted">
                {telemetry ? `${telemetry.deviceModel} • ${telemetry.lanIp}` : "Conectado"}
              </p>
            </div>
          </div>

          <button
            type="button"
            onClick={handleLogout}
            className="inline-flex items-center gap-1.5 rounded-lg border border-borderSubtle bg-surfaceAlt px-3 py-1.5 text-xs font-medium hover:opacity-90"
          >
            <LogOut className="w-3.5 h-3.5" aria-hidden="true" />
            <span>Sair</span>
          </button>
        </div>

        <nav
          aria-label="Módulos do Celpoint"
          role="tablist"
          className="max-w-7xl mx-auto px-4 flex gap-2 overflow-x-auto pb-2"
        >
          {tabs.map((tab) => (
            <button
              key={tab.id}
              type="button"
              role="tab"
              aria-selected={activeTab === tab.id}
              onClick={() => setActiveTab(tab.id)}
              className={`inline-flex items-center gap-2 px-3 py-1.5 rounded-lg text-sm whitespace-nowrap transition ${
                activeTab === tab.id
                  ? "bg-brand text-brandText font-semibold"
                  : "text-inkMuted hover:bg-surfaceAlt"
              }`}
            >
              {tab.icon}
              <span>{tab.label}</span>
              {tab.badge && (
                <span className="text-[11px] opacity-80 border border-current/30 rounded px-1.5">
                  {tab.badge}
                </span>
              )}
            </button>
          ))}
        </nav>
      </header>

      <main className="max-w-7xl mx-auto px-4 py-6">
        {activeTab === "system" && (
          <SystemRootPage
            client={client}
            token={token ?? "demo-token"}
            telemetry={telemetry}
            logs={logs}
            onTelemetryUpdated={setTelemetry}
          />
        )}

        {activeTab === "vault" && (
          <VaultDrivePage
            client={client}
            token={token ?? "demo-token"}
            telemetry={telemetry}
          />
        )}

        {activeTab === "camera" && (
          <CameraSentinelPage
            client={client}
            token={token ?? "demo-token"}
            latestCameraEvent={latestCameraEvent}
          />
        )}

        {activeTab === "voice" && (
          <RoadmapCard
            title="Voz, Telegram & Google Apps Script (Fase 4 — em desenvolvimento)"
            items={[
              "AudioHub único compartilhando microfone entre detecção sonora YAMNet e Wake-Word offline (Sherpa-ONNX).",
              "Agente híbrido Gemini Interactions API v1 (gemini-4-hydrogen) com Tool Calling + fallback offline + Piper TTS PT-BR.",
              "Envio via Telegram, E-mail, SMS nativo (SmsManager), Webhooks e Google Apps Script (Google Drive e Planilhas sem GApps)."
            ]}
          />
        )}
      </main>
    </div>
  );
};

const RoadmapCard: React.FC<{ title: string; items: string[] }> = ({ title, items }) => (
  <section className="rounded-xl border border-borderSubtle bg-surface p-6 max-w-3xl">
    <p className="text-xs font-semibold uppercase tracking-wide text-amber-500 mb-1">
      Roadmap planejado — ainda não implementado nesta versão
    </p>
    <h2 className="text-lg font-bold mb-3">{title}</h2>
    <ul className="list-disc pl-5 space-y-2 text-sm text-inkMuted">
      {items.map((item) => (
        <li key={item}>{item}</li>
      ))}
    </ul>
  </section>
);

export default App;
