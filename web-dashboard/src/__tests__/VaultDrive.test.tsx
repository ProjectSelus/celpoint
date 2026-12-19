import { describe, expect, it } from "vitest";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { DemoCelpointClient } from "../api/demoClient";
import { VaultDrivePage } from "../pages/VaultDrivePage";

describe("VaultDrivePage (Modo Demo)", () => {
  it("lista itens iniciais, navega em pasta, cria pasta, tranca/destranca e exige confirmação para excluir", async () => {
    const demo = new DemoCelpointClient();
    const telemetry = await demo.getTelemetry();

    render(<VaultDrivePage client={demo} token="demo-token" telemetry={telemetry} />);

    expect(await screen.findByText("README-Cofre.txt")).toBeInTheDocument();
    expect(screen.getByText("Documentos")).toBeInTheDocument();

    // Criar nova pasta
    fireEvent.click(screen.getByRole("button", { name: /Nova Pasta/i }));
    const folderInput = screen.getByPlaceholderText(/Nome da nova pasta/i);
    fireEvent.change(folderInput, { target: { value: "Contratos" } });
    fireEvent.click(screen.getByRole("button", { name: /^Criar$/i }));

    expect(await screen.findByText("Contratos")).toBeInTheDocument();

    // Navegar para Documentos
    fireEvent.click(screen.getByRole("button", { name: "Documentos" }));
    expect(await screen.findByText("Chaves-Recuperacao.txt")).toBeInTheDocument();

    // Voltar para raiz e trancar / destrancar
    fireEvent.click(screen.getByRole("button", { name: "Cofre" }));
    expect(await screen.findByText("README-Cofre.txt")).toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: /Trancar Cofre/i }));
    const unlockInput = await screen.findByLabelText(/Desbloquear Cofre com a Senha Mestra/i);
    fireEvent.change(unlockInput, { target: { value: "SenhaSegura123" } });
    fireEvent.click(screen.getByRole("button", { name: /Desbloquear Cofre/i }));

    await waitFor(() =>
      expect(screen.getByRole("button", { name: /Trancar Cofre/i })).toBeInTheDocument()
    );

    // Excluir exige confirmação explícita antes de apagar
    fireEvent.click(screen.getByRole("button", { name: /Excluir Contratos/i }));
    expect(screen.getByRole("alertdialog", { name: /Confirmar exclusão/i })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Contratos" })).toBeInTheDocument();

    fireEvent.click(screen.getByRole("button", { name: /Confirmar exclusão/i }));
    await waitFor(() => expect(screen.queryByText("Contratos")).not.toBeInTheDocument());
  });
});
