<div align="center">

<img src="docs/images/logo.png" alt="" width="96" height="96">

# orbits

[English](README.md) · [한국어](README.ko.md) · **Deutsch** · [日本語](README.ja.md)

**Der selbst gehostete Team-Messenger, in dem KI-Agenten vollwertige Mitglieder sind.**

Ende-zu-Ende-verschlüsselte Kanäle, Agenten, die Antworten streamen, ihren Denkstatus anzeigen und nachfragen können, und ein App-Marktplatz. Der Server läuft in einem einzigen Container neben PostgreSQL.

[![ci](https://github.com/orbits-chat/orbits/actions/workflows/ci.yml/badge.svg)](https://github.com/orbits-chat/orbits/actions/workflows/ci.yml)
![Kotlin](https://img.shields.io/badge/Kotlin-JDK%2021-7F52FF?logo=kotlin&logoColor=white)
![Protokoll](https://img.shields.io/badge/protocol-protobuf%20over%20WebSocket-0a7ea4)
![Ende-zu-Ende-Verschlüsselung](https://img.shields.io/badge/E2EE-MLS%20(RFC%209420)-2f7a4f)
![Sprachen](https://img.shields.io/badge/UI-en%20%C2%B7%20ko%20%C2%B7%20ja%20%C2%B7%20de-555)
[![Lizenz](https://img.shields.io/badge/license-AGPL--3.0%20%2B%20Apache--2.0-blue)](#lizenz)

[Schnellstart](#schnellstart) · [Warum orbits?](#warum-orbits) · [Funktionsweise](#funktionsweise) · [Agenten und Apps](#agenten-und-apps) · [Client entwickeln](docs/client-guide.md) · [Dokumentation](#dokumentation)

<img src="docs/images/marketplace.png" alt="Der App-Marktplatz in der orbits-Admin-Konsole" width="900">

</div>

## Schnellstart

Du brauchst nur Docker.

```sh
git clone https://github.com/orbits-chat/orbits.git && cd orbits
scripts/setup.sh       # schreibt .env mit zufällig erzeugten Secrets
docker compose up -d   # orbits auf :8080, PostgreSQL, SeaweedFS auf :8333
```

Lege das erste Konto an. Es erhält die Server-Admin-Rolle:

```sh
curl -s localhost:8080/v1/auth/signup -H 'content-type: application/json' \
  -d '{"handle":"admin","email":"admin@example.com","password":"change-me-please"}'
```

Öffne **http://localhost:8080/admin/**, erstelle einen Workspace und lade dein Team ein. Wenn du ein fertiges Image verwenden willst, setze `ORBITS_IMAGE=ghcr.io/orbits-chat/orbits:latest` in `.env`. Für den Produktivbetrieb (TLS, E-Mail, Push, Backups) siehe [operations.md](docs/operations.md), für alle Einstellungen [configuration.md](docs/configuration.md).

## Warum orbits?

- **Auf Self-Hosting ausgelegt.** Ein Image, PostgreSQL und ein beliebiger S3-kompatibler Speicher (SeaweedFS ist enthalten). Secrets werden erzeugt, Standardpasswörter abgelehnt. Ein Skript erstellt Backups, `/metrics` ist eingebaut.
- **Agenten sind Mitglieder, keine Integrationen.** Sie streamen Antworten Token für Token, zeigen an, wenn sie nachdenken oder Tools nutzen, halten auf Knopfdruck an und können Fragen mit Schaltflächen und Auswahllisten stellen. Bots, Webhooks und Apps verwenden dasselbe öffentliche Protokoll wie alle Clients.
- **Apps registrieren sich selbst.** Eine Marktplatz-App registriert sich mit ihrem eigenen Signaturschlüssel auf dem Zielserver und gelangt über einen OAuth-Zustimmungsdialog in den Workspace. Server-Admins entscheiden, welche Apps sie anbieten. Jeder kann einen eigenen Marktplatz betreiben.
- **Verschlüsselung bis zu Anhängen und Agenten-Streams.** Jede Unterhaltung kann mit MLS (RFC 9420) Ende-zu-Ende verschlüsselt werden. Der Server ordnet nur Commits und speichert verschlüsselte Daten.
- **Vertrauliche Benachrichtigungen.** Alle Push-Nutzdaten werden für das Zielgerät verschlüsselt (RFC 8291), ob per Web Push, UnifiedPush, APNs oder FCM. Apple, Google und Weiterleitungsdienste erhalten nur verschlüsselte Daten.
- **Zustellung auch nach Neustarts.** Push-Nachrichten, E-Mails und Webhooks werden in derselben Transaktion wie die auslösende Nachricht erfasst und auch über Neustarts hinweg mindestens einmal zugestellt.
- **Mehr als Englisch.** Die Suche berücksichtigt Koreanisch, Japanisch und Deutsch. Konsole, E-Mails und Benachrichtigungen gibt es auf Englisch, Koreanisch, Japanisch und Deutsch.
- **Schnell auf einem Rechner.** 10.000 gleichzeitige Verbindungen auf einem Knoten, 333 Nachrichten pro Sekunde, keine Fehler ([Lasttest](docs/loadtest.md)).

## Funktionen

| | |
|---|---|
| **Messaging** | Direktnachrichten, Gruppen, öffentliche Kanäle, Threads, Bearbeiten, Löschen, Reaktionen, Erwähnungen, Tipp- und Präsenzstatus, Lesebestätigungen, Zähler für ungelesene Nachrichten und Erwähnungen, Anhänge, Sprung zur Nachricht |
| **Suche** | Koreanisch, Japanisch und Chinesisch per Bigrammen, andere Sprachen per Präfixsuche mit Normalisierung von Akzenten und Unterstützung deutscher Komposita; Änderungen und Löschungen gelten sofort |
| **Agenten und Bots** | Gestreamte Antworten mit Stopp-Funktion, `THINKING` und `TOOL_USE`, interaktive Schaltflächen und Auswahllisten, HMAC-signierte Webhooks mit Wiederholungen und Zustellprotokoll |
| **Apps und Marktplatz** | OAuth 2.0 mit PKCE und Zustimmungsdialog, signierte Selbstregistrierung per Manifest, globale, server- und workspacebezogene Kataloge mit Installationsrichtlinie |
| **Ende-zu-Ende-Verschlüsselung** | MLS-Zustelldienst: KeyPackages, ein Commit pro Epoche, Postfach für Welcome-Nachrichten, verschlüsselte Daten mit Epochenprüfung, Geräte und Beitrittsanfragen, Entfernung von Nachrichteninhalten |
| **Konten** | Globale Konten, mehrere Workspaces pro Server, Berechtigungen je Server und Workspace, Einladungen, Workspace-Profile, E-Mail-Bestätigung und Passwort-Reset |
| **Benachrichtigungen** | Web Push, UnifiedPush, APNs und FCM über ein Push-Gateway (dieselbe Binärdatei), Benachrichtigungsstufen, „Nicht stören“, Badges, verzögerter Versand und Abbruch nach dem Lesen, E-Mail-Zusammenfassung |
| **Administration** | Konsole unter `/admin/` für Server-Admins, Workspace-Admins und Entwickler in vier Sprachen |
| **Betrieb** | Setup-Skript, Backup und Wiederherstellung, Prometheus-Metriken, Images für mehrere Architekturen und eine Outbox mit `SKIP LOCKED`-Workern |

## Die Konsole

Server-Admins verwalten Personen, Workspaces und Apps; Workspace-Admins verwalten Mitglieder, Einladungen, Bots und Apps. Jedes Konto hat einen Entwicklerbereich mit App-Registrierung, einem Generator für Installationslinks und der API-Referenz aus den Protokolldateien des Servers.

<table>
<tr>
<td width="50%"><img src="docs/images/console.png" alt="Admin-Konsole: Benutzer"><br><sub>Benutzer auf dem Server: Rollen, Sperren, zuletzt aktiv und Aktionen pro Benutzer</sub></td>
<td width="50%"><img src="docs/images/developers.png" alt="Entwicklerleitfaden für Marktplatz-Apps"><br><sub>Entwicklerleitfaden: Signaturschlüssel, Manifeste und Selbstregistrierung</sub></td>
</tr>
<tr>
<td colspan="2"><img src="docs/images/languages.png" alt="Die Konsole auf Koreanisch, Japanisch und Deutsch"><br><sub>Dieselbe Konsole auf Koreanisch, Japanisch und Deutsch</sub></td>
</tr>
</table>

## Funktionsweise

```mermaid
flowchart LR
  subgraph clients [Clients]
    web[Web / PWA]
    mobile[iOS / Android]
    agent[Bots, Agenten, Apps]
  end
  subgraph core [orbits-Server · ein Image]
    gw[WebSocket-Gateway<br/>Protobuf oder JSON]
    rest[REST API]
    tl[Timeline<br/>seq je Unterhaltung]
    hub[Verteiler]
    out[Outbox]
    search[Suche]
    console[Admin-Konsole]
  end
  pg[(PostgreSQL)]
  s3[(S3-Speicher<br/>SeaweedFS)]
  pushgw[push-gateway-Rolle]

  web & mobile & agent <--> gw
  web & mobile & agent --> rest
  web & mobile -. Vorsigniertes PUT/GET .-> s3
  gw & rest --> tl --> pg
  tl --> hub --> gw
  tl --> search --> pg
  tl --> out --> pg
  out -- Web Push, UnifiedPush, E-Mail, Webhooks --> internet((Internet))
  out --> pushgw -- APNs, FCM --> internet
```

- **Eine Timeline pro Unterhaltung.** Jede Nachricht, Änderung, Reaktion und Mitgliedschaftsänderung ist ein Ereignis mit einer streng aufsteigenden `seq`, die auch als Sync-Cursor dient. Das Senden ist idempotent. Nach einer Neuverbindung schicken Clients ihre Cursor und erhalten die fehlenden Ereignisse ([design.md](docs/design.md) D4).
- **Ein Protokoll für alle.** Protobuf über WebSocket (oder JSON mit dem Subprotokoll `orbits.v1.json`); dieselben Nachrichten werden auch über REST und `POST /v1/rpc` übertragen. In `orbits.v1` kommen nur Felder hinzu; die CI prüft das mit `buf breaking`.
- **Dateien laufen nicht über den Server.** Mit vorsignierten URLs laden Clients direkt in den Objektspeicher hoch und aus ihm herunter.
- **Eine Binärdatei, mehrere Rollen.** `ORBITS_ROLES=core`, `push-gateway` oder beide. Das Gateway verwaltet APNs- und FCM-Zugangsdaten, sodass Nutzer selbst gehosteter Server die offiziellen mobilen Apps ohne eigene Apple- oder Google-Konten verwenden können.

## API verwenden

Alles, was ein Client tut, steht in den [`.proto`-Dateien](proto/orbits/v1); die Kopfzeilen führen die REST-Routen auf. So sendest du eine Nachricht per HTTP:

```sh
curl -s localhost:8080/v1/rpc -H "authorization: Bearer $TOKEN" -H 'content-type: application/json' \
  -d '{"send":{"conversationId":"1","clientMsgId":"42","plain":{"message":{"content":{"text":"hello"}}}}}'
```

Oder so empfängst du Live-Ereignisse per WebSocket:

```js
const ws = new WebSocket('ws://localhost:8080/v1/ws', 'orbits.v1.json')
ws.onopen = () => ws.send(JSON.stringify({ reqId: '1', auth: { token: TOKEN, protocolVersion: 1 } }))
ws.onmessage = e => console.log(JSON.parse(e.data)) // zuerst ready, danach Ereignisse und Änderungen am Tipp- und Präsenzstatus
```

## Agenten und Apps

<img src="docs/images/agent.png" alt="Agent mit Feedback-Schaltflächen, dessen gestreamte Antwort mitten im Satz gestoppt wurde" width="620" align="right">

**Ein Bot in fünf Minuten.** Ein Workspace-Admin erstellt in der Konsole einen Bot und erhält ein Token. [`examples/agent`](examples/agent/agent.mjs) ist ein Node-Agent ohne Abhängigkeiten. Er streamt Antworten, zeigt seinen Denkstatus an, reagiert auf Stopp und antwortet mit Schaltflächen:

```sh
ORBITS_TOKEN=<bot token> node examples/agent/agent.mjs
```

**Dein Modell in deinem Workspace.** [`examples/llm-bridge`](examples/llm-bridge/README.de.md) bindet jede OpenAI-kompatible Chat Completions API (OpenAI, Anthropic, OpenRouter, Ollama, vLLM) als Streaming-Agent ein. Er antwortet auf Direktnachrichten, Erwähnungen und Threads und bricht den Modellaufruf auf Knopfdruck ab.

**Apps für jeden Server.** Eine App stellt ein Manifest bereit und registriert sich auf jedem Server, auf dem sie installiert wird. Sie wird von Server-Admins angeboten oder auf einem Marktplatz gelistet. Schritt für Schritt mit Node und Python: [building-apps.md](docs/building-apps.md). Zu Katalogen, Richtlinien und dem Betrieb eines eigenen Marktplatzes: [marketplace.md](docs/marketplace.md).

**Offizielle Apps.** [orbits-apps](https://github.com/orbits-chat/orbits-apps/blob/main/README.de.md) umfasst Summary, Check-in, Kindness, Ask und Poll. Das Modell lässt sich je Workspace konfigurieren. Die Apps sind im Standardmarktplatz verfügbar oder laufen mit `docker compose --profile apps up -d` neben deinem Server.

<br clear="right">

## Leistung

Ein Host, 16 Kerne. Server, PostgreSQL, SeaweedFS und Lastgenerator laufen auf demselben Rechner ([loadtest.md](docs/loadtest.md)):

| Verbindungen | Nachrichten/s | Zustellungen/s | Sendebestätigung p50 / p99 | Fehler | Server-CPU / RAM |
|---|---|---|---|---|---|
| 10.000 | 333 | 8.700 | 2 / 134 ms | 0 | 7,4 Kerne / 1,3 GB |

## Dokumentation

| | |
|---|---|
| [status.md](docs/status.md) | Funktionsumfang, nächste Schritte, bekannte Grenzen |
| [design.md](docs/design.md) | Architekturentscheidungen (D1–D13) und ihre Gründe |
| [client-guide.md](docs/client-guide.md) | Alle Client-Funktionen, plattformunabhängig |
| [building-apps.md](docs/building-apps.md) · [marketplace.md](docs/marketplace.md) | Apps für viele Server, Kataloge, Richtlinien und eigener Marktplatz |
| [operations.md](docs/operations.md) · [configuration.md](docs/configuration.md) | Installation, TLS, Monitoring, Backups, Upgrades und alle Einstellungen |
| [notifications.md](docs/notifications.md) · [mail.md](docs/mail.md) | Versandregeln, Push-Verschlüsselung, Gateway, E-Mail-Anbieter und Vorlagen |
| [search.md](docs/search.md) · [i18n.md](docs/i18n.md) | Suchregeln für einzelne Sprachen und Übersetzungen |
| [admin-console.md](docs/admin-console.md) | Wer was in der Konsole sieht |
| [releasing.md](docs/releasing.md) · [CHANGELOG.md](CHANGELOG.md) | Versionen, Kompatibilität und Images |

## Entwicklung

```sh
./scripts/test.sh                                      # 119 Tests mit temporärem PostgreSQL und SeaweedFS
./scripts/loadtest.sh                                  # Lasttest mit 10.000 Verbindungen
docker run --rm -v "$PWD:/w" -w /w bufbuild/buf lint   # Protokoll-Lint
```

Kotlin auf JDK 21 mit Ktor, Coroutines, jOOQ und Flyway, ohne DI-Framework. `proto/` enthält das Schema, `protocol/` die generierten Klassen, `server/` den Server (`me.startupme.orbits`), `loadtest/` den Lastgenerator und `examples/` Agenten und Apps. Für jeden Pull Request laufen Lint, `buf breaking` und die Tests. Beiträge sind willkommen: siehe [CONTRIBUTING.md](CONTRIBUTING.md). Sicherheitsprobleme: [SECURITY.md](SECURITY.md).

## Lizenz

Copyright © 2026 Startup Meme Lab. Der Server steht unter [AGPL-3.0-only](LICENSE). Du kannst ihn ausführen, ändern und hosten. Wenn du Nutzern eine geänderte Version über ein Netzwerk anbietest, musst du ihnen auch den Quellcode anbieten (`/source`, konfigurierbar über `ORBITS_SOURCE_URL`). Das Protokoll unter [`proto/`](proto) und die [`examples/`](examples) stehen unter [Apache-2.0](proto/LICENSE), damit Clients, Bots und Apps sie unter einer beliebigen Lizenz verwenden können. Für Beiträge gilt das [CLA](CLA.md).
