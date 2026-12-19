import { describe, expect, it, vi } from "vitest";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { validateChargePolicy } from "../api/celpointClient";
import { DemoCelpointClient } from "../api/demoClient";
import { AuthScreen } from "../components/AuthScreen";
import { SystemRootPage } from "../pages/SystemRootPage";

describe("validateChargePolicy", () => {
  it("aceita faixas válidas e rejeita diferença menor que 5%", () => {
    expect(validateChargePolicy({ enabled: true, minPercent: 40, maxPercent: 60 })).toBeNull();
    expect(validateChargePolicy({ enabled: true, minPercent: 58, maxPercent: 60 })).not.toBeNull();
    expect(validateChargePolicy({ enabled: true, minPercent: 10, maxPercent: 60 })).not.toBeNull();
  });
});

describe("AuthScreen", () => {
  it("valida senha curta e confirmação no primeiro acesso antes de autenticar", async () => {
    const onAuth = vi.fn().mockResolvedValue(undefined);
    const onDemo = vi.fn();

    render(
      <AuthScreen
        initialized={false}
        serverUnavailable={false}
        onAuthenticate={onAuth}
        onEnterDemo={onDemo}
      />
    );

    const input = screen.getByLabelText(/Nova senha mestra/i);
    const confirmInput = screen.getByLabelText(/Confirmar senha mestra/i);

    fireEvent.change(input, { target: { value: "123" } });
    fireEvent.blur(input);
    expect(input).toHaveAttribute("aria-invalid", "true");
    fireEvent.submit(input.closest("form")!);
    expect(onAuth).not.toHaveBeenCalled();

    // Senhas divergentes não submetem
    fireEvent.change(input, { target: { value: "SenhaSegura123" } });
    fireEvent.change(confirmInput, { target: { value: "OutraSenha123" } });
    fireEvent.blur(confirmInput);
    fireEvent.submit(input.closest("form")!);
    expect(screen.getByText(/As senhas digitadas não conferem/i)).toBeInTheDocument();
    expect(onAuth).not.toHaveBeenCalled();

    // Confirmação idêntica submete
    fireEvent.change(confirmInput, { target: { value: "SenhaSegura123" } });
    fireEvent.submit(input.closest("form")!);

    await waitFor(() => expect(onAuth).toHaveBeenCalledWith("SenhaSegura123"));
  });
});

describe("SystemRootPage", () => {
  it("renderiza telemetria simulada e salva nova política de carga", async () => {
    const demo = new DemoCelpointClient();
    const initialSnap = await demo.getTelemetry();
    const initialLogs = await demo.getLogs("demo-token");
    const onUpdate = vi.fn();

    render(
      <SystemRootPage
        client={demo}
        token="demo-token"
        telemetry={initialSnap}
        logs={initialLogs}
        onTelemetryUpdated={onUpdate}
      />
    );

    expect(screen.getByText(/54%/)).toBeInTheDocument();
    expect(screen.getByText(/Root Ativo/i)).toBeInTheDocument();

    const maxInput = screen.getByLabelText(/Pausar carga em/i);
    fireEvent.change(maxInput, { target: { value: "70" } });
    fireEvent.click(screen.getByRole("button", { name: /Salvar Política de Carga/i }));

    await waitFor(() =>
      expect(screen.getByText(/Política de carga salva e aplicada/i)).toBeInTheDocument()
    );
    expect(onUpdate).toHaveBeenCalled();
  });
});
