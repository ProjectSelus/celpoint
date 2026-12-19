import React, { useCallback, useEffect, useId, useRef, useState } from "react";
import {
  Download,
  Eye,
  File as FileIcon,
  Folder,
  FolderPlus,
  HardDrive,
  Laptop,
  Lock,
  Pencil,
  Search,
  Trash2,
  Unlock,
  Upload,
  X
} from "lucide-react";
import {
  CelpointClient,
  SystemTelemetrySnapshot,
  VaultItemDto,
  VaultStatusDto
} from "../api/celpointClient";
import { formatBytes } from "../utils/format";

interface VaultDrivePageProps {
  client: CelpointClient;
  token: string;
  telemetry: SystemTelemetrySnapshot | null;
}

export const VaultDrivePage: React.FC<VaultDrivePageProps> = ({
  client,
  token,
  telemetry
}) => {
  const [currentPath, setCurrentPath] = useState("");
  const [items, setItems] = useState<VaultItemDto[]>([]);
  const [status, setStatus] = useState<VaultStatusDto | null>(null);
  const [loading, setLoading] = useState(true);
  const [errorMsg, setErrorMsg] = useState<string | null>(null);

  const [searchTerm, setSearchTerm] = useState("");
  const [newFolderOpen, setNewFolderOpen] = useState(false);
  const [newFolderName, setNewFolderName] = useState("");
  const [unlockPass, setUnlockPass] = useState("");
  const [unlocking, setUnlocking] = useState(false);

  const [uploadPercent, setUploadPercent] = useState<number | null>(null);
  const [uploadName, setUploadName] = useState<string | null>(null);
  const [dragActive, setDragActive] = useState(false);

  const [renamingPath, setRenamingPath] = useState<string | null>(null);
  const [renameValue, setRenameValue] = useState("");
  const [confirmDeleteItem, setConfirmDeleteItem] = useState<VaultItemDto | null>(null);

  const [showMountHelp, setShowMountHelp] = useState(false);

  const [previewItem, setPreviewItem] = useState<VaultItemDto | null>(null);
  const [previewUrl, setPreviewUrl] = useState<string | null>(null);
  const [previewText, setPreviewText] = useState<string | null>(null);
  const dialogRef = useRef<HTMLDialogElement | null>(null);

  const fileInputRef = useRef<HTMLInputElement | null>(null);
  const dialogTitleId = useId();
  const unlockInputId = useId();
  const folderInputId = useId();
  const searchInputId = useId();

  const isUnlocked = Boolean(status?.unlocked);

  const refresh = useCallback(
    async (targetPath = currentPath) => {
      setLoading(true);
      setErrorMsg(null);
      try {
        const res = await client.listVault(token, targetPath);
        setCurrentPath(res.path);
        setItems(res.items);
        setStatus(res.status);
      } catch (err) {
        setErrorMsg(err instanceof Error ? err.message : "Erro ao carregar cofre.");
      } finally {
        setLoading(false);
      }
    },
    [client, currentPath, token]
  );

  useEffect(() => {
    refresh("");
  }, [client, token]); // eslint-disable-line react-hooks/exhaustive-deps

  useEffect(() => {
    const dialog = dialogRef.current;
    if (!dialog) return;
    if (!("closedBy" in HTMLDialogElement.prototype)) {
      const handleBackdropClick = (event: MouseEvent) => {
        if (event.target !== dialog) return;
        const rect = dialog.getBoundingClientRect();
        const inside =
          rect.top <= event.clientY &&
          event.clientY <= rect.top + rect.height &&
          rect.left <= event.clientX &&
          event.clientX <= rect.left + rect.width;
        if (!inside) {
          dialog.close();
        }
      };
      dialog.addEventListener("click", handleBackdropClick);
      return () => dialog.removeEventListener("click", handleBackdropClick);
    }
    return undefined;
  }, [previewItem]);

  const openPreview = async (item: VaultItemDto) => {
    setPreviewText(null);
    setPreviewUrl(null);
    setPreviewItem(item);

    const baseMime = item.mimeType.split(";")[0].trim().toLowerCase();
    const isTextLike =
      baseMime.startsWith("text/") && baseMime !== "text/html"
        ? true
        : baseMime === "application/json";

    if (isTextLike) {
      try {
        const text = await client.readVaultText(token, item.path);
        setPreviewText(text);
      } catch (err) {
        setPreviewText(err instanceof Error ? err.message : "Não foi possível ler o arquivo.");
      }
    } else if (
      (baseMime.startsWith("image/") && baseMime !== "image/svg+xml") ||
      baseMime.startsWith("video/") ||
      baseMime === "application/pdf"
    ) {
      try {
        const ticket = await client.createTicket(token, `file:${item.path}`);
        setPreviewUrl(client.getVaultFileUrlWithTicket(ticket, item.path, false));
      } catch (err) {
        setErrorMsg(err instanceof Error ? err.message : "Falha ao autorizar visualização.");
        setPreviewItem(null);
        return;
      }
    }

    setTimeout(() => {
      const dlg = dialogRef.current;
      if (dlg && typeof dlg.showModal === "function" && !dlg.open) {
        dlg.showModal();
      }
    }, 0);
  };

  const closePreview = () => {
    const dlg = dialogRef.current;
    if (dlg && typeof dlg.close === "function" && dlg.open) {
      dlg.close();
    }
    setPreviewItem(null);
    setPreviewUrl(null);
    setPreviewText(null);
  };

  const handleDownload = async (item: VaultItemDto) => {
    setErrorMsg(null);
    try {
      const ticket = await client.createTicket(token, `file:${item.path}`);
      const url = client.getVaultFileUrlWithTicket(ticket, item.path, true);
      const a = document.createElement("a");
      a.href = url;
      a.download = item.name;
      document.body.appendChild(a);
      a.click();
      a.remove();
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : "Falha ao iniciar download.");
    }
  };

  const handleUploadFiles = async (fileList: FileList | File[]) => {
    if (!isUnlocked) {
      setErrorMsg("Desbloqueie o cofre antes de enviar arquivos.");
      return;
    }
    const files = Array.from(fileList);
    if (files.length === 0) return;
    setErrorMsg(null);
    try {
      for (const file of files) {
        const target = currentPath ? `${currentPath}/${file.name}` : file.name;
        setUploadName(file.name);
        setUploadPercent(0);
        await client.uploadVaultFile(token, target, file, (pct) => setUploadPercent(pct));
      }
      await refresh(currentPath);
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : "Falha ao enviar arquivo.");
    } finally {
      setUploadPercent(null);
      setUploadName(null);
    }
  };

  const handleCreateFolder = async (e: React.FormEvent) => {
    e.preventDefault();
    const trimmed = newFolderName.trim();
    if (!trimmed) return;
    setErrorMsg(null);
    try {
      const target = currentPath ? `${currentPath}/${trimmed}` : trimmed;
      await client.createVaultFolder(token, target);
      setNewFolderName("");
      setNewFolderOpen(false);
      await refresh(currentPath);
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : "Erro ao criar pasta.");
    }
  };

  const handleRenameSubmit = async (e: React.FormEvent, item: VaultItemDto) => {
    e.preventDefault();
    const trimmed = renameValue.trim();
    if (!trimmed || trimmed === item.name) {
      setRenamingPath(null);
      return;
    }
    const parent = item.path.includes("/") ? item.path.slice(0, item.path.lastIndexOf("/")) : "";
    const destPath = parent ? `${parent}/${trimmed}` : trimmed;
    setErrorMsg(null);
    try {
      await client.moveVaultItem(token, item.path, destPath);
      setRenamingPath(null);
      await refresh(currentPath);
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : "Erro ao renomear.");
    }
  };

  const handleConfirmDelete = async () => {
    if (!confirmDeleteItem) return;
    setErrorMsg(null);
    try {
      await client.deleteVaultItem(token, confirmDeleteItem.path);
      setConfirmDeleteItem(null);
      await refresh(currentPath);
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : "Erro ao excluir.");
    }
  };

  const handleLockToggle = async () => {
    if (!status) return;
    setErrorMsg(null);
    try {
      if (status.unlocked) {
        const updated = await client.lockVault(token);
        setStatus(updated);
        setNewFolderOpen(false);
        setRenamingPath(null);
        setConfirmDeleteItem(null);
      }
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : "Erro ao trancar o cofre.");
    }
  };

  const handleUnlockSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!unlockPass) return;
    setUnlocking(true);
    setErrorMsg(null);
    try {
      const updated = await client.unlockVault(token, unlockPass);
      setStatus(updated);
      setUnlockPass("");
      await refresh(currentPath);
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : "Senha incorreta.");
    } finally {
      setUnlocking(false);
    }
  };

  const breadcrumbs = currentPath ? currentPath.split("/") : [];
  const filteredItems = items.filter((it) =>
    it.name.toLowerCase().includes(searchTerm.trim().toLowerCase())
  );

  const usedPct =
    status && status.quotaBytes > 0
      ? Math.min(100, Math.round((status.usedBytes / status.quotaBytes) * 100))
      : 0;

  const davUrl = telemetry
    ? `https://${telemetry.lanIp}:${telemetry.httpsPort}/dav`
    : "https://<IP_DO_CELULAR>:8443/dav";

  const previewBaseMime = previewItem?.mimeType.split(";")[0].trim().toLowerCase() ?? "";

  return (
    <div className="space-y-5">
      <div className="grid grid-cols-1 lg:grid-cols-3 gap-4">
        <div className="lg:col-span-2 rounded-xl border border-borderSubtle bg-surface p-5 space-y-3">
          <div className="flex flex-wrap items-center justify-between gap-3">
            <div className="flex items-center gap-2.5">
              {isUnlocked ? (
                <Unlock className="w-5 h-5 text-emerald-500" aria-hidden="true" />
              ) : (
                <Lock className="w-5 h-5 text-amber-500" aria-hidden="true" />
              )}
              <div>
                <h2 className="text-base font-bold">Mini-Drive Cofre (AES-256-GCM)</h2>
                <p className="text-xs text-inkMuted">
                  {isUnlocked
                    ? "Desbloqueado — arquivos cifrados em blocos de 64 KB no disco."
                    : "Cofre trancado — digite a senha mestra para ler, alterar ou montar via WebDAV."}
                </p>
              </div>
            </div>

            <div className="flex items-center gap-2">
              <button
                type="button"
                onClick={() => setShowMountHelp((prev) => !prev)}
                className="inline-flex items-center gap-1.5 rounded-lg border border-borderSubtle bg-surfaceAlt px-3 py-1.5 text-xs font-semibold hover:opacity-90"
              >
                <Laptop className="w-4 h-4 text-brand" aria-hidden="true" />
                <span>Montar Z:\ no Windows</span>
              </button>

              {isUnlocked && (
                <button
                  type="button"
                  onClick={handleLockToggle}
                  className="inline-flex items-center gap-1.5 rounded-lg border border-amber-500/40 bg-amber-500/10 text-amber-500 px-3 py-1.5 text-xs font-semibold hover:opacity-90"
                >
                  <Lock className="w-3.5 h-3.5" aria-hidden="true" />
                  <span>Trancar Cofre</span>
                </button>
              )}
            </div>
          </div>

          <div className="space-y-1.5">
            <div className="flex items-center justify-between text-xs text-inkMuted">
              <span className="inline-flex items-center gap-1.5">
                <HardDrive className="w-3.5 h-3.5 text-brand" aria-hidden="true" />
                {status
                  ? `${formatBytes(status.usedBytes)} usados de ${formatBytes(status.quotaBytes)} (${status.fileCount} arquivos)`
                  : "Carregando cota..."}
              </span>
              <span>{usedPct}%</span>
            </div>
            <progress max={100} value={usedPct} className="w-full h-2" />
          </div>
        </div>

        <div className="rounded-xl border border-borderSubtle bg-surface p-5 flex flex-col justify-between">
          <div>
            <p className="text-xs font-medium text-inkMuted">Tráfego WebDAV / Cofre</p>
            <div className="mt-2 grid grid-cols-2 gap-3 text-sm">
              <div className="rounded-lg bg-surfaceAlt p-2.5">
                <span className="block text-[11px] text-inkMuted">Recebido (Upload)</span>
                <strong className="font-mono">
                  {status ? formatBytes(status.webDavBytesIn) : "--"}
                </strong>
              </div>
              <div className="rounded-lg bg-surfaceAlt p-2.5">
                <span className="block text-[11px] text-inkMuted">Enviado (Download)</span>
                <strong className="font-mono">
                  {status ? formatBytes(status.webDavBytesOut) : "--"}
                </strong>
              </div>
            </div>
          </div>
          <p className="text-[11px] text-inkMuted mt-3">
            Armazenamento: volume interno privado do Celpoint
          </p>
        </div>
      </div>

      {showMountHelp && (
        <section className="rounded-xl border border-brand/40 bg-surface p-5 space-y-2 text-sm">
          <h3 className="font-semibold">Montar o Mini-Drive como unidade Z:\ no Windows Explorer</h3>
          <p className="text-xs text-inkMuted">
            Use o IP local do celular mostrado na tela dele e execute no PowerShell do Windows (na
            pasta do projeto):
          </p>
          <pre className="rounded-lg bg-canvas border border-borderSubtle p-3 text-xs font-mono overflow-x-auto">
            {`powershell -ExecutionPolicy Bypass -File .\\scripts\\mount-webdav-windows.ps1 -HostAddress ${
              telemetry?.lanIp ?? "<IP_DO_CELULAR>"
            } -TrustCa`}
          </pre>
          <p className="text-xs text-inkMuted">
            URL WebDAV: <code className="font-mono">{davUrl}</code> (usuário:{" "}
            <code>celpoint</code>, senha: sua senha mestra). O Windows bloqueia arquivos acima de
            ~50 MB pelo WebClient nativo; para arquivos maiores, envie diretamente por este painel.
          </p>
        </section>
      )}

      {status && !status.unlocked && (
        <form
          onSubmit={handleUnlockSubmit}
          className="rounded-xl border border-amber-500/40 bg-amber-500/10 p-4 flex flex-wrap items-end gap-3"
        >
          <div className="flex-1 min-w-[220px]">
            <label htmlFor={unlockInputId} className="block text-xs font-semibold mb-1">
              Desbloquear Cofre com a Senha Mestra
            </label>
            <input
              id={unlockInputId}
              type="password"
              required
              autoComplete="current-password"
              value={unlockPass}
              onChange={(e) => setUnlockPass(e.target.value)}
              className="cp-input"
              placeholder="Digite sua senha mestra"
            />
          </div>
          <button
            type="submit"
            disabled={unlocking}
            className="rounded-lg bg-brand text-brandText font-semibold px-4 py-2.5 text-sm hover:opacity-90 disabled:opacity-60"
          >
            {unlocking ? "Desbloqueando..." : "Desbloquear Cofre"}
          </button>
        </form>
      )}

      {errorMsg && (
        <div
          role="alert"
          className="rounded-lg border border-red-500/40 bg-red-500/10 px-4 py-2.5 text-sm text-red-500"
        >
          {errorMsg}
        </div>
      )}

      {confirmDeleteItem && (
        <div
          role="alertdialog"
          aria-label="Confirmar exclusão"
          className="rounded-xl border border-red-500/40 bg-red-500/10 p-4 flex flex-wrap items-center justify-between gap-3"
        >
          <p className="text-sm">
            Excluir permanentemente{" "}
            <strong>{confirmDeleteItem.isDirectory ? "a pasta" : "o arquivo"}</strong>{" "}
            <code>{confirmDeleteItem.name}</code>?
          </p>
          <div className="flex items-center gap-2">
            <button
              type="button"
              onClick={handleConfirmDelete}
              className="rounded-lg bg-red-600 text-white px-3.5 py-1.5 text-xs font-semibold hover:opacity-90"
            >
              Confirmar exclusão
            </button>
            <button
              type="button"
              onClick={() => setConfirmDeleteItem(null)}
              className="rounded-lg border border-borderSubtle bg-surface px-3.5 py-1.5 text-xs font-semibold"
            >
              Cancelar
            </button>
          </div>
        </div>
      )}

      <div
        onDragOver={(e) => {
          if (!isUnlocked) return;
          e.preventDefault();
          setDragActive(true);
        }}
        onDragLeave={() => setDragActive(false)}
        onDrop={(e) => {
          e.preventDefault();
          setDragActive(false);
          if (!isUnlocked) {
            setErrorMsg("Desbloqueie o cofre antes de enviar arquivos.");
            return;
          }
          if (e.dataTransfer.files?.length) {
            handleUploadFiles(e.dataTransfer.files);
          }
        }}
        className={`rounded-xl border bg-surface p-5 space-y-4 transition ${
          dragActive ? "border-brand ring-2 ring-brand/40" : "border-borderSubtle"
        }`}
      >
        <div className="flex flex-wrap items-center justify-between gap-3">
          <nav aria-label="Caminho no cofre" className="flex flex-wrap items-center gap-1.5 text-sm">
            <button
              type="button"
              onClick={() => refresh("")}
              className="font-semibold hover:text-brand"
            >
              Cofre
            </button>
            {breadcrumbs.map((seg, idx) => {
              const target = breadcrumbs.slice(0, idx + 1).join("/");
              return (
                <React.Fragment key={target}>
                  <span className="text-inkMuted">/</span>
                  <button
                    type="button"
                    onClick={() => refresh(target)}
                    className="font-medium hover:text-brand"
                  >
                    {seg}
                  </button>
                </React.Fragment>
              );
            })}
          </nav>

          <div className="flex flex-wrap items-center gap-2">
            <div className="relative">
              <label htmlFor={searchInputId} className="visually-hidden">
                Filtrar arquivos nesta pasta
              </label>
              <Search
                className="w-4 h-4 text-inkMuted absolute left-2.5 top-1/2 -translate-y-1/2"
                aria-hidden="true"
              />
              <input
                id={searchInputId}
                type="search"
                value={searchTerm}
                onChange={(e) => setSearchTerm(e.target.value)}
                placeholder="Filtrar pasta..."
                className="cp-input pl-8 py-1.5 text-sm w-44"
              />
            </div>

            <button
              type="button"
              disabled={!isUnlocked}
              onClick={() => setNewFolderOpen((v) => !v)}
              className="inline-flex items-center gap-1.5 rounded-lg border border-borderSubtle bg-surfaceAlt px-3 py-1.5 text-xs font-semibold hover:opacity-90 disabled:opacity-50"
            >
              <FolderPlus className="w-4 h-4 text-brand" aria-hidden="true" />
              <span>Nova Pasta</span>
            </button>

            <input
              ref={fileInputRef}
              type="file"
              multiple
              className="visually-hidden"
              onChange={(e) => {
                if (e.target.files) {
                  handleUploadFiles(e.target.files);
                  e.target.value = "";
                }
              }}
            />
            <button
              type="button"
              disabled={!isUnlocked}
              title={isUnlocked ? "Enviar arquivos" : "Desbloqueie o cofre para enviar arquivos"}
              onClick={() => fileInputRef.current?.click()}
              className="inline-flex items-center gap-1.5 rounded-lg bg-brand text-brandText px-3.5 py-1.5 text-xs font-semibold hover:opacity-90 disabled:opacity-50"
            >
              <Upload className="w-4 h-4" aria-hidden="true" />
              <span>Enviar Arquivos</span>
            </button>
          </div>
        </div>

        {newFolderOpen && isUnlocked && (
          <form onSubmit={handleCreateFolder} className="flex flex-wrap items-center gap-2">
            <label htmlFor={folderInputId} className="visually-hidden">
              Nome da nova pasta
            </label>
            <input
              id={folderInputId}
              type="text"
              required
              value={newFolderName}
              onChange={(e) => setNewFolderName(e.target.value)}
              placeholder="Nome da nova pasta"
              className="cp-input max-w-xs py-1.5 text-sm"
            />
            <button
              type="submit"
              className="rounded-lg bg-brand text-brandText px-3 py-1.5 text-xs font-semibold"
            >
              Criar
            </button>
            <button
              type="button"
              onClick={() => setNewFolderOpen(false)}
              className="rounded-lg border border-borderSubtle px-3 py-1.5 text-xs"
            >
              Cancelar
            </button>
          </form>
        )}

        {uploadPercent !== null && (
          <div className="rounded-lg bg-surfaceAlt p-3 space-y-1.5">
            <div className="flex justify-between text-xs">
              <span>Cifrando e enviando: {uploadName}</span>
              <span>{uploadPercent}%</span>
            </div>
            <progress max={100} value={uploadPercent} className="w-full h-2" />
          </div>
        )}

        <div className="divide-y divide-borderSubtle rounded-lg border border-borderSubtle overflow-hidden">
          {loading ? (
            <div className="p-6 text-center text-sm text-inkMuted">Carregando arquivos...</div>
          ) : filteredItems.length === 0 ? (
            <div className="p-8 text-center text-sm text-inkMuted">
              {isUnlocked
                ? "Pasta vazia. Arraste arquivos para cá ou clique em Enviar Arquivos."
                : "Pasta vazia."}
            </div>
          ) : (
            filteredItems.map((item) => {
              const isRenaming = renamingPath === item.path;
              return (
                <div
                  key={item.path}
                  className="flex flex-wrap items-center justify-between gap-3 px-4 py-2.5 bg-surface hover:bg-surfaceAlt/50 transition"
                >
                  <div className="flex items-center gap-3 min-w-0 flex-1">
                    {item.isDirectory ? (
                      <Folder className="w-5 h-5 text-amber-400 shrink-0" aria-hidden="true" />
                    ) : (
                      <FileIcon className="w-5 h-5 text-brand shrink-0" aria-hidden="true" />
                    )}

                    {isRenaming ? (
                      <form
                        onSubmit={(e) => handleRenameSubmit(e, item)}
                        className="flex items-center gap-2 flex-1"
                      >
                        <input
                          type="text"
                          value={renameValue}
                          onChange={(e) => setRenameValue(e.target.value)}
                          aria-label={`Novo nome para ${item.name}`}
                          className="cp-input py-1 text-sm max-w-xs"
                          autoFocus
                        />
                        <button
                          type="submit"
                          className="rounded bg-brand text-brandText px-2.5 py-1 text-xs font-semibold"
                        >
                          Salvar
                        </button>
                        <button
                          type="button"
                          onClick={() => setRenamingPath(null)}
                          className="rounded border border-borderSubtle px-2.5 py-1 text-xs"
                        >
                          Cancelar
                        </button>
                      </form>
                    ) : item.isDirectory ? (
                      <button
                        type="button"
                        onClick={() => refresh(item.path)}
                        className="text-sm font-medium text-left truncate hover:text-brand"
                      >
                        {item.name}
                      </button>
                    ) : (
                      <div className="min-w-0">
                        <p className="text-sm font-medium truncate">{item.name}</p>
                        <p className="text-xs text-inkMuted">
                          {formatBytes(item.sizeBytes)} •{" "}
                          {new Date(item.lastModifiedMs).toLocaleString()}
                        </p>
                      </div>
                    )}
                  </div>

                  {!isRenaming && isUnlocked && (
                    <div className="flex items-center gap-1.5">
                      {!item.isDirectory && (
                        <>
                          <button
                            type="button"
                            onClick={() => openPreview(item)}
                            title="Visualizar"
                            aria-label={`Visualizar ${item.name}`}
                            className="p-1.5 rounded-md border border-borderSubtle hover:bg-surfaceAlt"
                          >
                            <Eye className="w-4 h-4" aria-hidden="true" />
                          </button>
                          <button
                            type="button"
                            onClick={() => handleDownload(item)}
                            title="Baixar"
                            aria-label={`Baixar ${item.name}`}
                            className="p-1.5 rounded-md border border-borderSubtle hover:bg-surfaceAlt"
                          >
                            <Download className="w-4 h-4" aria-hidden="true" />
                          </button>
                        </>
                      )}
                      <button
                        type="button"
                        onClick={() => {
                          setRenamingPath(item.path);
                          setRenameValue(item.name);
                        }}
                        title="Renomear"
                        aria-label={`Renomear ${item.name}`}
                        className="p-1.5 rounded-md border border-borderSubtle hover:bg-surfaceAlt"
                      >
                        <Pencil className="w-4 h-4" aria-hidden="true" />
                      </button>
                      <button
                        type="button"
                        onClick={() => setConfirmDeleteItem(item)}
                        title="Excluir"
                        aria-label={`Excluir ${item.name}`}
                        className="p-1.5 rounded-md border border-red-500/30 text-red-500 hover:bg-red-500/10"
                      >
                        <Trash2 className="w-4 h-4" aria-hidden="true" />
                      </button>
                    </div>
                  )}
                </div>
              );
            })
          )}
        </div>
      </div>

      <dialog
        ref={dialogRef}
        {...({ closedby: "any" } as Record<string, string>)}
        aria-labelledby={dialogTitleId}
        onClose={closePreview}
        className="cp-dialog shadow-2xl"
      >
        {previewItem && (
          <div className="flex flex-col max-h-[85vh]">
            <div className="flex items-center justify-between gap-3 px-5 py-3.5 border-b border-borderSubtle">
              <h3 id={dialogTitleId} className="font-semibold text-sm truncate">
                {previewItem.name}
              </h3>
              <button
                type="button"
                onClick={closePreview}
                aria-label="Fechar visualização"
                className="p-1.5 rounded-md border border-borderSubtle hover:bg-surfaceAlt"
              >
                <X className="w-4 h-4" aria-hidden="true" />
              </button>
            </div>
            <div className="p-5 overflow-auto flex-1">
              {previewUrl && previewBaseMime.startsWith("image/") && previewBaseMime !== "image/svg+xml" ? (
                <img
                  src={previewUrl}
                  alt={previewItem.name}
                  className="max-w-full max-h-[65vh] mx-auto rounded-lg"
                />
              ) : previewUrl && previewBaseMime.startsWith("video/") ? (
                <video
                  src={previewUrl}
                  controls
                  className="w-full max-h-[65vh] rounded-lg"
                />
              ) : previewUrl && previewBaseMime === "application/pdf" ? (
                <iframe
                  title={previewItem.name}
                  src={previewUrl}
                  sandbox="allow-same-origin"
                  className="w-full h-[65vh] rounded-lg border border-borderSubtle"
                />
              ) : previewText !== null ? (
                <pre className="whitespace-pre-wrap text-xs font-mono bg-canvas border border-borderSubtle rounded-lg p-4">
                  {previewText}
                </pre>
              ) : (
                <div className="space-y-3 text-sm text-inkMuted">
                  <p>
                    Pré-visualização inline indisponível por segurança para{" "}
                    <code>{previewItem.mimeType}</code>.
                  </p>
                  <button
                    type="button"
                    onClick={() => handleDownload(previewItem)}
                    className="inline-flex items-center gap-2 rounded-lg bg-brand text-brandText px-4 py-2 text-xs font-semibold"
                  >
                    <Download className="w-4 h-4" aria-hidden="true" />
                    <span>Baixar arquivo</span>
                  </button>
                </div>
              )}
            </div>
          </div>
        )}
      </dialog>
    </div>
  );
};
