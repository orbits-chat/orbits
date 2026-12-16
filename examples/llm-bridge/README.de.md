# LLM bridge

[English](README.md) · [한국어](README.ko.md) · **Deutsch** · [日本語](README.ja.md)

Eine OAuth-App, die jedes Modell mit einer **OpenAI-kompatiblen Chat Completions API** als Agent zu orbits-Workspaces hinzufügt: OpenAI, Anthropic Claude, OpenRouter, Ollama, vLLM, LM Studio und alles andere, was `/v1/chat/completions` unterstützt. Eine Datei, keine Abhängigkeiten, Node 22+.

Die App antwortet auf **Direktnachrichten**, **Erwähnungen** und in **Threads, in denen sie bereits geantwortet hat**. Während das Modell nachdenkt, sehen Mitglieder den Denkstatus. Die Antwort wird Token für Token gestreamt; eine Stopp-Schaltfläche bricht den Modellaufruf ab. Die endgültige Antwort bleibt als normale Nachricht gespeichert. In Kanälen antwortet die App im Thread der Nachricht, in der sie erwähnt wurde.

## Starten

1. **Registriere die App** im Entwicklerbereich der Admin-Konsole (`/admin/#/apps`) oder über `POST /v1/apps`: Redirect-URI `http://localhost:3001/callback`, Scope `channels:create` (weitere Berechtigungen sind nicht nötig). Bewahre Client-ID und Client-Secret auf.
2. **Starte die Bridge** mit einem Modell:

   | Anbieter | `LLM_BASE_URL` | Schlüssel |
   |---|---|---|
   | OpenAI | `https://api.openai.com/v1` (Standard) | `LLM_API_KEY` |
   | Anthropic Claude | `https://api.anthropic.com/v1` | `LLM_API_KEY` (Chat-Completions-Kompatibilitätsschicht) |
   | OpenRouter | `https://openrouter.ai/api/v1` | `LLM_API_KEY` |
   | Ollama (lokal) | `http://localhost:11434/v1` | keiner |
   | vLLM / LM Studio | `http://localhost:8000/v1` | keiner oder der selbst konfigurierte Schlüssel |

   `LLM_MODEL` ist eine Modell-ID aus der Modellliste des Anbieters. Beispiel mit Claude:

   ```sh
   CLIENT_ID=app_... CLIENT_SECRET=... \
   LLM_BASE_URL=https://api.anthropic.com/v1 LLM_API_KEY=sk-ant-... LLM_MODEL=claude-opus-5-5 \
   ORBITS_URL=http://localhost:8080 node bridge.mjs
   ```

3. **Installiere die App:** Öffne http://localhost:3001, klicke auf **Add to orbits** und wähle im Zustimmungsdialog einen Workspace, den du verwaltest. Schicke dem Bot dann eine Direktnachricht oder füge ihn zu einem Kanal hinzu und erwähne ihn dort.

Du kannst die App in beliebig vielen Workspaces installieren. Jede Installation hat einen eigenen Bot mit eigenem Token; die Bridge hält je Installation eine Verbindung offen. Tokens werden in `installations.json` (Dateimodus `600`) gespeichert, sodass die Verbindungen nach einem Neustart wiederhergestellt werden. Wenn du die App in orbits deinstallierst, wird das Token widerrufen und von der Bridge gelöscht.

## Einstellungen

| Variable | Standard | Beschreibung |
|---|---|---|
| `CLIENT_ID`, `CLIENT_SECRET` | erforderlich | aus der App-Registrierung |
| `LLM_MODEL` | erforderlich | Modellname, wie ihn der Anbieter erwartet |
| `LLM_BASE_URL` | `https://api.openai.com/v1` | OpenAI-kompatible Basis-URL des Anbieters |
| `LLM_API_KEY` | keiner | wird als `Authorization: Bearer` gesendet |
| `SYSTEM_PROMPT` | kurzer Prompt für einen Teamchat-Assistenten | |
| `HISTORY_MESSAGES` | `30` | letzte Nachrichten (bzw. der Thread), die dem Modell als Kontext dienen |
| `ORBITS_URL` | `http://localhost:8080` | Browser-Adresse für den orbits-Zustimmungsdialog |
| `ORBITS_API` / `ORBITS_WS` | `ORBITS_URL` / zugehöriges `ws(s)://.../v1/ws` | Adressen, unter denen die Bridge orbits erreicht, falls abweichend |
| `PORT`, `REDIRECT_URI` | `3001`, `http://localhost:3001/callback` | eigene Webseite und Callback der Bridge |
| `INSTALLATIONS_FILE` | `installations.json` | Speicherort der Installations-Tokens |

## Funktionsweise

- **Kontext:** In einem Thread wird der ganze Thread verwendet, sonst die letzten `HISTORY_MESSAGES` Nachrichten der Unterhaltung. Bot-Nachrichten werden zu Beiträgen mit Rolle `assistant`; andere Beiträge erhalten die Rolle `user` und den Namen im Workspace als Präfix (`Minji Kim: ...`), damit das Modell die Personen unterscheiden kann.
- **Streaming:** `StreamStart` beim ersten Token, gebündelte `StreamDelta`-Events alle 150 ms und `StreamEnd` mit dem vollständigen Text. Bis zum ersten Token wird `THINKING` angezeigt.
- **Stopp:** Das `StreamCancel` eines Mitglieds bricht die HTTP-Anfrage an das Modell ab; die bisherige Antwort bleibt als Nachricht erhalten.
- **Schleifen:** Bot-Nachrichten werden ignoriert, damit sich zwei Agenten nicht endlos unterhalten.
- **Nicht unterstützt:** Ende-zu-Ende-verschlüsselte Unterhaltungen (der Bot müsste zum Lesen MLS-Mitglied sein) und Tool-Aufrufe.
