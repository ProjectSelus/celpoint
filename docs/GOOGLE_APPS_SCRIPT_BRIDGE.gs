/**
 * Celpoint — Google Apps Script Bridge (Drive & Sheets)
 *
 * [STATUS: Template pronto para a Fase 4 — integração no app ainda em desenvolvimento]
 *
 * Permite que o celular Android (mesmo em Custom ROM sem Google Play Services / GApps)
 * envie logs/eventos para o Google Planilhas e faça upload de fotos/mini-clipes para o Google Drive
 * via HTTPS POST autenticado por token secreto.
 *
 * Passos de implantação:
 * 1. Acesse https://script.google.com e crie um novo projeto.
 * 2. Cole este código em Code.gs.
 * 3. Em "Configurações do projeto" > "Propriedades do script", adicione:
 *    - CELPOINT_SECRET : token longo e aleatório (no PowerShell: [guid]::NewGuid().ToString("N") + [guid]::NewGuid().ToString("N"))
 *    - SHEET_ID        : trecho após "/d/" na URL da planilha (ex: .../spreadsheets/d/<SHEET_ID>/edit)
 *    - DRIVE_FOLDER_ID : trecho após "/folders/" na URL da pasta (ex: .../folders/<DRIVE_FOLDER_ID>)
 * 4. Clique em "Implantar" > "Nova implantação" > Tipo "App da Web":
 *    - Executar como: "Eu"
 *    - Quem pode acessar: "Qualquer pessoa" (protegido pelo CELPOINT_SECRET no corpo JSON)
 *    - Na tela "O Google não verificou este app", clique em "Avançado" > "Acessar (não seguro)" para autorizar seu próprio script.
 */

var MAX_UPLOAD_BYTES = 10 * 1024 * 1024; // 10 MB (limite seguro para Base64 no Apps Script)

function doPost(e) {
  try {
    if (!e || !e.postData || !e.postData.contents) {
      return jsonResponse(false, { error: "Corpo da requisição vazio." });
    }

    var payload = JSON.parse(e.postData.contents);
    var props = PropertiesService.getScriptProperties();
    var expectedSecret = props.getProperty("CELPOINT_SECRET");

    if (!expectedSecret || !constantTimeEquals(String(payload.secret || ""), expectedSecret)) {
      return jsonResponse(false, { error: "Não autorizado." });
    }

    var action = payload.action;

    if (action === "ping") {
      return jsonResponse(true, {
        message: "Celpoint Apps Script Bridge ativo.",
        timestamp: new Date().toISOString()
      });
    }

    if (action === "append_sheet_row") {
      var sheetId = props.getProperty("SHEET_ID");
      if (!sheetId) {
        return jsonResponse(false, { error: "SHEET_ID não configurado nas propriedades." });
      }
      var ss = SpreadsheetApp.openById(sheetId);
      var sheetName = sanitizeSheetName(payload.sheetName || "Eventos");
      var sheet = ss.getSheetByName(sheetName) || ss.insertSheet(sheetName);
      var rawValues = Array.isArray(payload.values) ? payload.values.slice(0, 20) : [];
      var safeValues = rawValues.map(sanitizeCellValue);
      var row = [new Date().toISOString()].concat(safeValues);
      sheet.appendRow(row);
      return jsonResponse(true, { sheet: sheetName, rowNumber: sheet.getLastRow() });
    }

    if (action === "upload_drive_file") {
      var folderId = props.getProperty("DRIVE_FOLDER_ID");
      if (!folderId) {
        return jsonResponse(false, { error: "DRIVE_FOLDER_ID não configurado nas propriedades." });
      }
      if (!payload.base64Data || !payload.fileName) {
        return jsonResponse(false, { error: "fileName e base64Data são obrigatórios." });
      }
      if (String(payload.base64Data).length > Math.ceil(MAX_UPLOAD_BYTES * 1.4)) {
        return jsonResponse(false, { error: "Arquivo excede o limite de 10 MB." });
      }
      var bytes = Utilities.base64Decode(payload.base64Data);
      if (bytes.length > MAX_UPLOAD_BYTES) {
        return jsonResponse(false, { error: "Arquivo excede o limite de 10 MB." });
      }
      var safeName = sanitizeFileName(String(payload.fileName));
      var mimeType = payload.mimeType || "application/octet-stream";
      var blob = Utilities.newBlob(bytes, mimeType, safeName);
      var folder = DriveApp.getFolderById(folderId);
      var createdFile = folder.createFile(blob);
      return jsonResponse(true, {
        fileId: createdFile.getId(),
        fileName: createdFile.getName(),
        url: createdFile.getUrl()
      });
    }

    return jsonResponse(false, { error: "Ação desconhecida." });
  } catch (err) {
    Logger.log("Celpoint Bridge error: " + String(err));
    return jsonResponse(false, { error: "Erro interno ao processar requisição." });
  }
}

function sanitizeCellValue(val) {
  if (typeof val === "number" || typeof val === "boolean") return val;
  var s = String(val === null || val === undefined ? "" : val).slice(0, 2000);
  if (/^[=+\-@\t\r]/.test(s)) {
    return "'" + s;
  }
  return s;
}

function sanitizeSheetName(name) {
  return String(name).replace(/[\\/?*\[\]:]/g, "_").slice(0, 50) || "Eventos";
}

function sanitizeFileName(name) {
  return name.replace(/[\\/:*?"<>|\x00-\x1f]/g, "_").slice(0, 120) || "arquivo.bin";
}

function constantTimeEquals(a, b) {
  if (a.length !== b.length) return false;
  var diff = 0;
  for (var i = 0; i < a.length; i++) {
    diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  }
  return diff === 0;
}

function jsonResponse(ok, data) {
  var body = { ok: ok, data: data };
  return ContentService
    .createTextOutput(JSON.stringify(body))
    .setMimeType(ContentService.MimeType.JSON);
}
