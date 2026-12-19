import { describe, it, expect, vi } from "vitest";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { CameraSentinelPage } from "../pages/CameraSentinelPage";
import { DemoCelpointClient } from "../api/demoClient";

describe("CameraSentinelPage", () => {
  it("carrega status demo, altera modo de alarme, edita ROI por teclado/ponteiro, revela RTSP e valida números", async () => {
    const client = new DemoCelpointClient();
    const maskSpy = vi.spyOn(client, "updateCameraMask");
    const testSpy = vi.spyOn(client, "testAlert");
    const saveCfgSpy = vi.spyOn(client, "updateCameraConfig");

    render(<CameraSentinelPage client={client} token="demo-token" />);

    await waitFor(() => {
      expect(screen.getByText("Visualização & Zonas Ignoradas (ROI)")).toBeInTheDocument();
    });

    // Alterna modo de alarme para DISARMED ("Pausar")
    fireEvent.click(screen.getByRole("button", { name: "Pausar" }));
    await waitFor(() => {
      expect(screen.getByText("Desarmada")).toBeInTheDocument();
    });

    // Marca célula 0 por ponteiro e célula 1 via click de teclado e salva
    const cell0 = screen.getByRole("button", { name: /^Célula 0 \(/i });
    const cell1 = screen.getByRole("button", { name: /^Célula 1 \(/i });
    fireEvent.pointerDown(cell0);
    fireEvent.pointerUp(window);
    fireEvent.click(cell1);
    fireEvent.click(screen.getByRole("button", { name: /Salvar Zonas/i }));

    await waitFor(() => {
      expect(maskSpy).toHaveBeenCalledTimes(1);
    });
    expect(maskSpy.mock.calls[0][1]).toMatch(/^g16x12:c0/);

    // Ativa RTSP para verificar mascaramento e revelação sob demanda
    const rtspCheck = screen.getByLabelText(/Servidor RTSP embutido/i);
    fireEvent.click(rtspCheck);
    expect(screen.getByText(/rtsp:\/\/celpoint@/i)).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: /Revelar credencial RTSP/i }));
    await waitFor(() => {
      expect(screen.getByText(/demoRtsp92kQ/i)).toBeInTheDocument();
    });

    // Valida edição de string numérica (limpar campo e tentar salvar dá mensagem de erro limpa sem NaN)
    const sensInput = screen.getByLabelText(/Sensibilidade/i);
    fireEvent.change(sensInput, { target: { value: "" } });
    fireEvent.click(screen.getByRole("button", { name: /Salvar Configurações da Câmera/i }));
    expect(await screen.findByRole("alert")).toHaveTextContent(/número inteiro válido/i);
    expect(saveCfgSpy).not.toHaveBeenCalled();

    // Dispara teste de alertas
    fireEvent.click(screen.getByRole("button", { name: /Testar Canais/i }));
    await waitFor(() => {
      expect(testSpy).toHaveBeenCalledTimes(1);
    });
  });

  it("exibe aviso explícito quando permissão CAMERA não está concedida no aparelho", async () => {
    const client = new DemoCelpointClient();
    vi.spyOn(client, "getCameraStatus").mockResolvedValueOnce({
      ...(await client.getCameraStatus()),
      cameraPermissionGranted: false,
      active: false
    });

    render(<CameraSentinelPage client={client} token="demo-token" />);

    expect(await screen.findByRole("alert")).toHaveTextContent(/Permissão de câmera \(CAMERA\) ainda não concedida/i);
  });
});
