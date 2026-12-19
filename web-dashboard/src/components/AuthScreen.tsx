import React, { useId, useState } from "react";
import { AlertCircle, Eye, EyeOff, Lock, PlayCircle, ShieldCheck } from "lucide-react";

interface AuthScreenProps {
  initialized: boolean;
  serverUnavailable: boolean;
  onAuthenticate: (password: string) => Promise<void>;
  onEnterDemo: () => void;
}

export const AuthScreen: React.FC<AuthScreenProps> = ({
  initialized,
  serverUnavailable,
  onAuthenticate,
  onEnterDemo
}) => {
  const [password, setPassword] = useState("");
  const [confirmPassword, setConfirmPassword] = useState("");
  const [showPassword, setShowPassword] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const [serverError, setServerError] = useState<string | null>(null);
  const [touched, setTouched] = useState(false);
  const [confirmTouched, setConfirmTouched] = useState(false);

  const inputId = useId();
  const hintId = useId();
  const errorId = useId();
  const confirmId = useId();
  const confirmErrorId = useId();

  const clientInvalid = touched && password.length < 8;
  const confirmInvalid = !initialized && confirmTouched && confirmPassword !== password;
  const describedBy = clientInvalid ? `${hintId} ${errorId}` : hintId;

  const handleSubmit = async (e: React.FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    setTouched(true);
    if (!initialized) setConfirmTouched(true);
    setServerError(null);
    if (password.length < 8) {
      return;
    }
    if (!initialized && confirmPassword !== password) {
      return;
    }
    setSubmitting(true);
    try {
      await onAuthenticate(password);
    } catch (err) {
      setServerError(err instanceof Error ? err.message : "Falha na autenticação.");
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <div className="min-h-screen flex items-center justify-center p-4 bg-canvas text-ink">
      <div className="w-full max-w-md rounded-2xl border border-borderSubtle bg-surface p-6 shadow-xl">
        <div className="flex items-center gap-3 mb-4">
          <div className="p-2.5 rounded-xl bg-surfaceAlt text-brand">
            <ShieldCheck className="w-6 h-6" aria-hidden="true" />
          </div>
          <div>
            <h1 className="text-xl font-bold tracking-tight">Celpoint Hub 24/7</h1>
            <p className="text-sm text-inkMuted">
              {initialized
                ? "Acesse o painel local do dispositivo"
                : "Primeiro acesso: crie a senha mestra do painel e do cofre"}
            </p>
          </div>
        </div>

        {serverUnavailable && (
          <div
            role="status"
            className="mb-4 rounded-xl border border-amber-500/40 bg-amber-500/10 p-3 text-sm"
          >
            Não foi possível conectar ao celular neste endereço. Verifique se o aplicativo Celpoint
            está ativo no aparelho e conectado ao mesmo Wi-Fi, ou use o <strong>Modo Demo</strong>{" "}
            abaixo para testar a interface no PC.
          </div>
        )}

        {!initialized && (
          <div className="mb-4 rounded-xl border border-amber-500/30 bg-amber-500/10 p-3 text-xs">
            <strong>Importante:</strong> esta senha também protege os arquivos criptografados do
            Mini-Drive. Se ela for esquecida, não há recuperação de senha para os arquivos já salvos.
          </div>
        )}

        <form onSubmit={handleSubmit} noValidate className="space-y-4">
          <input
            type="text"
            name="username"
            autoComplete="username"
            defaultValue="celpoint"
            className="visually-hidden"
            tabIndex={-1}
            aria-hidden="true"
          />

          <div className="cp-field">
            <label htmlFor={inputId} className="block text-sm font-medium mb-1">
              {initialized ? "Senha mestra" : "Nova senha mestra"}
            </label>
            <p id={hintId} className="text-xs text-inkMuted mb-2">
              Mínimo de 8 caracteres. Você pode colar uma senha do seu gerenciador.
            </p>

            <div className="relative">
              <input
                id={inputId}
                name="password"
                type={showPassword ? "text" : "password"}
                required
                minLength={8}
                autoComplete={initialized ? "current-password" : "new-password"}
                enterKeyHint={initialized ? "done" : "next"}
                value={password}
                onChange={(e) => {
                  setPassword(e.target.value);
                  if (serverError) setServerError(null);
                }}
                onBlur={() => setTouched(true)}
                aria-describedby={describedBy}
                aria-invalid={clientInvalid ? "true" : "false"}
                className={`cp-input pr-11 ${clientInvalid ? "user-invalid-fallback" : ""}`}
                placeholder="Digite sua senha mestra"
              />
              <button
                type="button"
                onClick={() => setShowPassword((prev) => !prev)}
                aria-label={showPassword ? "Ocultar senha" : "Mostrar senha"}
                className="absolute right-2 top-1/2 -translate-y-1/2 p-1.5 rounded-md text-inkMuted hover:text-ink"
              >
                {showPassword ? (
                  <EyeOff className="w-4 h-4" aria-hidden="true" />
                ) : (
                  <Eye className="w-4 h-4" aria-hidden="true" />
                )}
              </button>
            </div>

            <div id={errorId} className="cp-error-msg">
              <AlertCircle className="w-4 h-4 shrink-0" aria-hidden="true" />
              <span>A senha mestra deve ter pelo menos 8 caracteres.</span>
            </div>
          </div>

          {!initialized && (
            <div className="cp-field">
              <label htmlFor={confirmId} className="block text-sm font-medium mb-1">
                Confirmar senha mestra
              </label>
              <input
                id={confirmId}
                name="confirmPassword"
                type={showPassword ? "text" : "password"}
                required
                autoComplete="new-password"
                enterKeyHint="done"
                value={confirmPassword}
                onChange={(e) => setConfirmPassword(e.target.value)}
                onBlur={() => setConfirmTouched(true)}
                aria-describedby={confirmInvalid ? confirmErrorId : undefined}
                aria-invalid={confirmInvalid ? "true" : "false"}
                className={`cp-input ${confirmInvalid ? "user-invalid-fallback" : ""}`}
                placeholder="Repita a senha mestra"
              />
              {confirmInvalid && (
                <div id={confirmErrorId} className="cp-error-msg" style={{ display: "flex" }}>
                  <AlertCircle className="w-4 h-4 shrink-0" aria-hidden="true" />
                  <span>As senhas digitadas não conferem.</span>
                </div>
              )}
            </div>
          )}

          {serverError && (
            <div
              role="alert"
              className="flex items-center gap-2 rounded-lg border border-red-500/40 bg-red-500/10 px-3 py-2 text-sm text-red-500"
            >
              <AlertCircle className="w-4 h-4 shrink-0" aria-hidden="true" />
              <span>{serverError}</span>
            </div>
          )}

          <button
            type="submit"
            disabled={submitting}
            className="w-full inline-flex items-center justify-center gap-2 rounded-lg bg-brand text-brandText font-semibold py-2.5 px-4 transition opacity-100 hover:opacity-90 disabled:opacity-60"
          >
            <Lock className="w-4 h-4" aria-hidden="true" />
            <span>
              {submitting
                ? "Validando..."
                : initialized
                  ? "Entrar no Painel"
                  : "Salvar Senha e Entrar"}
            </span>
          </button>
        </form>

        <div className="mt-5 pt-4 border-t border-borderSubtle">
          <button
            type="button"
            onClick={onEnterDemo}
            className="w-full inline-flex items-center justify-center gap-2 rounded-lg border border-borderSubtle bg-surfaceAlt py-2 px-4 text-sm font-medium hover:opacity-90"
          >
            <PlayCircle className="w-4 h-4 text-brand" aria-hidden="true" />
            <span>Abrir Modo Demo (Preview Local)</span>
          </button>
        </div>
      </div>
    </div>
  );
};
