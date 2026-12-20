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

  it("alinha grade ROI em retrato, usa roving tabIndex em 32x24, aceita smtpUser apikey e gerencia token webhook", async () => {
    const client = new DemoCelpointClient();
    const saveAlertsSpy = vi.spyOn(client, "updateAlertConfig");
    const genTokenSpy = vi.spyOn(client, "createPresenceWebhookToken");
    const revokeTokenSpy = vi.spyOn(client, "revokePresenceWebhookTokens");

    render(<CameraSentinelPage client={client} token="demo-token" />);

    const img = await screen.findByAltText("Frame recente da Câmera Sentinela");
    Object.defineProperty(img, "naturalWidth", { value: 720, configurable: true });
    Object.defineProperty(img, "naturalHeight", { value: 1280, configurable: true });
    fireEvent.load(img);
    expect(screen.getByTestId("roi-stage").style.aspectRatio).toBe("720 / 1280");

    // Alterna para grade 32x24 e verifica roving tabIndex (apenas 1 parada de Tab)
    fireEvent.click(screen.getByRole("button", { name: "Grade 32×24" }));
    const cells = screen.getAllByRole("button", { name: /^Célula \d+ \(/i });
    expect(cells.length).toBe(768);
    expect(cells.filter((el) => el.getAttribute("tabindex") === "0").length).toBe(1);
    expect(cells[0]).toHaveAttribute("tabindex", "0");

    fireEvent.keyDown(cells[0], { key: "ArrowRight" });
    expect(cells[0]).toHaveAttribute("tabindex", "-1");
    expect(cells[1]).toHaveAttribute("tabindex", "0");

    fireEvent.keyDown(cells[1], { key: "ArrowDown" });
    expect(cells[1]).toHaveAttribute("tabindex", "-1");
    expect(cells[33]).toHaveAttribute("tabindex", "0");

    // Home/End respeitam a linha atual; Ctrl+End vai até o fim da grade (767)
    fireEvent.keyDown(cells[33], { key: "End" });
    expect(cells[63]).toHaveAttribute("tabindex", "0");
    fireEvent.keyDown(cells[63], { key: "Home" });
    expect(cells[32]).toHaveAttribute("tabindex", "0");
    fireEvent.keyDown(cells[32], { key: "End", ctrlKey: true });
    expect(cells[767]).toHaveAttribute("tabindex", "0");

    // Formulário SMTP aceita smtpUser não-email ("apikey") e controla smtpStartTls
    fireEvent.change(screen.getByLabelText("Usuário SMTP"), { target: { value: "apikey" } });
    fireEvent.click(screen.getByLabelText("Usar STARTTLS no SMTP"));
    fireEvent.click(screen.getByRole("button", { name: "Salvar Canais de Alerta" }));
    await waitFor(() => {
      expect(saveAlertsSpy).toHaveBeenCalledTimes(1);
    });
    expect(saveAlertsSpy.mock.calls[0][1].smtpUser).toBe("apikey");
    expect(saveAlertsSpy.mock.calls[0][1].smtpStartTls).toBe(false);

    // Geração e revogação do token restrito de webhook de presença
    fireEvent.click(screen.getByRole("button", { name: "Gerar Token Webhook" }));
    await waitFor(() => {
      expect(genTokenSpy).toHaveBeenCalledTimes(1);
    });
    expect(screen.getByText(/demo\.webhook\./i)).toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: "Revogar Tokens Webhook" }));
    await waitFor(() => {
      expect(revokeTokenSpy).toHaveBeenCalledTimes(1);
    });
    expect(screen.queryByText(/demo\.webhook\./i)).not.toBeInTheDocument();
  });

  it("gera novo ticket escopado ao clicar em Baixar no modal de mídia", async () => {
    const client = new DemoCelpointClient();
    const ticketSpy = vi.spyOn(client, "createTicket");
    const anchorClickSpy = vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(() => {});
    try {
      vi.spyOn(client, "getCameraMediaUrlWithTicket").mockImplementation(
        (ticket: string, kind: string) =>
          `https://example.test/api/v1/camera/media/${kind}/clip.mp4?ticket=${ticket}`
      );

      render(<CameraSentinelPage client={client} token="demo-token" />);
      await waitFor(() => {
        expect(screen.getByText(/Clipes \(/i)).toBeInTheDocument();
      });

      const openButtons = await screen.findAllByRole("button", { name: /Ver clipe/i });
      const countBeforeOpen = ticketSpy.mock.calls.length;
      fireEvent.click(openButtons[0]);

      const downloadBtn = await screen.findByRole("button", { name: "Baixar", hidden: true });
      const countBeforeDownload = ticketSpy.mock.calls.length;
      expect(countBeforeDownload).toBe(countBeforeOpen + 1);

      fireEvent.click(downloadBtn);
      await waitFor(() => {
        expect(ticketSpy.mock.calls.length).toBe(countBeforeDownload + 1);
      });
      expect(anchorClickSpy).toHaveBeenCalledTimes(1);
    } finally {
      anchorClickSpy.mockRestore();
    }
  });
});
