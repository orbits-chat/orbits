# Operations

Running an orbits server with docker compose: install, expose, monitor, back up, upgrade.

## Install

```sh
scripts/setup.sh          # writes .env with random secrets (never overwrites an existing one)
$EDITOR .env              # ORBITS_PUBLIC_URL, ORBITS_S3_PUBLIC_ENDPOINT, mail (docs/mail.md), ...
docker compose up -d
```

The first account to sign up becomes the server admin; sign it up right away. The server refuses to start with the
development passwords of older setups (`ORBITS_INSECURE_DEFAULTS=true` overrides that, for throwaway machines only).
Every variable is listed in [configuration.md](configuration.md).

## Exposing it

- Put a TLS reverse proxy in front (Caddy, nginx, Traefik). Proxy `/` including WebSocket upgrades on `/v1/ws` to
  port 8080, and set `ORBITS_TRUST_PROXY=true` so rate limits see client IPs from `X-Forwarded-For`.
- Clients upload and download files directly from the object storage with presigned URLs. Proxy a second host name
  to SeaweedFS port 8333 and set `ORBITS_S3_PUBLIC_ENDPOINT` to it. Presigned URLs are signed for that host, so the
  proxy must pass the `Host` header through unchanged.
- Only those two entry points need to be public. Keep PostgreSQL closed, and keep 8333 closed except through the proxy.
- `ORBITS_PUBLIC_URL` must be the public URL: links in mails point there.
- Serve `/onboarding/workspace/` and its assets from the server. If a reverse proxy also hosts the PWA, route this path
  to the server instead of the PWA's `index.html` (the included PWA nginx config does this). Browser entry links should
  use the PWA origin so sign-in and the workspace it creates can share the same session. Native apps load the page on
  their configured API origin. On public servers, configure working mail **before** deploying this version: unverified accounts (including admins) cannot create workspaces. Setup sends a six-digit code to the account email, valid for ten minutes with five attempts; confirming it resumes setup, not creation. Private servers and joining existing workspaces do not require this code. Existing verification links still work. Initial email invitations require mail.
- Public hosted signup is advertised by `GET /v1/auth/web-signup` (`ServerPolicy.public_server`). The page is `/onboarding/workspace/signup.html` on the selected server. Native apps pass `native=1`, then sign in separately; no app session token is put in a URL. The verification page uses the existing session-bound onboarding grant for `email-status`, `email-send` and `email-confirm` under `/v1/workspace-onboarding/`.

## Monitoring

`/metrics` serves Prometheus metrics when `ORBITS_METRICS_TOKEN` is set (setup.sh sets one); scrape it with
`Authorization: Bearer <token>`. Besides JVM metrics (`jvm_memory_*`, `jvm_gc_pause_*`, threads) and HTTP timings
(`ktor_http_server_requests_seconds_count`, `ktor_http_server_requests_seconds_sum`):

| Metric | Meaning |
|---|---|
| `orbits_connections` | Open WebSockets |
| `orbits_events_total{kind}` | Timeline events appended (plain, ciphertext, mls_commit, membership, ...) |
| `orbits_push_total{channel,result}` | Push deliveries: OK, GONE (unregistered), FAILED |
| `orbits_mail_total{kind,result}` | Mails sent or failed after retries and fallback |
| `orbits_webhook_total{result}` | Bot webhook deliveries: delivered, dropped |
| `orbits_outbox_overdue_seconds` | Seconds since the oldest unfinished job was due, including leased work; zero for an empty queue or future retries. Server only, not a standalone push gateway. |
| `orbits_outbox_dropped_total{kind}` | Jobs abandoned after permanent failure or exhausted retries |

Worth alerting on: rising `FAILED` pushes or failed mails (credentials or provider trouble), GC pauses above ~200 ms.
`GET /health` answers `ok` for load balancers. Its `X-Orbits-Version` response header reports the serving build
version; it is not cached, so a smoke check can distinguish a rollout from a healthy older deployment.

Outgoing pushes, mail and webhooks wait in the `outbox` table across restarts. If the oldest job is more than five
minutes overdue (one worker lease), check worker logs and DB availability. Group by kind without reading payloads:
`select kind, count(*), min(due_at) from outbox where due_at <= extract(epoch from now()) * 1000 group by kind`.
Check provider errors and dropped jobs separately: a queue can drain by discarding work. Don't reset leases or replay
jobs blindly; delivery is at least once.

## Backup and restore

```sh
scripts/backup.sh                     # -> backups/<UTC timestamp>/{postgres.dump, s3/, env}
scripts/restore.sh backups/<stamp>    # replaces the running deployment's data
```

A backup holds the database (messages, accounts, sessions, the VAPID key), every uploaded file, and `.env` with all
secrets. Store it encrypted and off the machine. To restore on a new machine: copy `backups/<stamp>/env` to `.env`,
`docker compose up -d`, then `scripts/restore.sh backups/<stamp>`. Restores were tested by wiping the volumes and
restoring, including file downloads.

E2EE conversations are backed up as ciphertext; only the members' devices hold the keys.

### Deletions after the backup

A backup still holds what people deleted after it was taken. The server records every deleted account, workspace,
conversation and message (internal ids only) in `deletion_log` and copies that log to `deletion-log.txt` in the object
storage within ten seconds. When it starts on a restored database it deletes those items again **before serving**, and
logs `replayed N deletions`. Deletions newer than the copy, or lost together with the object storage, cannot be replayed.

- Restoring *because* of an accidental deletion? Remove `deletion-log.txt` from the bucket before starting the server.
- `the deletion log ... belongs to another database` means the bucket was used by a different server, or the backup
  predates version 44 of the schema. Nothing is replayed or overwritten; delete again by hand what is listed in the
  file, then remove it.

## Retention

Checked hourly: feedback is deleted after one year, closed abuse reports one year after closing, administrator access
records after two years, sign-in and password attempts (`login_log`: account id, address, result; never what was typed)
after 90 days, workspace verification codes after a day, the deletion log after 35 days (keep backups for
less than that). Container logs are not the server's: limit their age on the host.

## Upgrades

Back up, then either `git pull && docker compose up -d --build`, or with released images (`ORBITS_IMAGE` in `.env`,
[releasing.md](releasing.md)) change the tag and run `docker compose pull orbits && docker compose up -d`. Database migrations run on start and only move forward;
to go back, restore the backup taken before the upgrade.

## Before going live

- [ ] `.env` from `scripts/setup.sh`, not copied from anywhere public; file mode 600.
- [ ] TLS on both public hosts; `ORBITS_PUBLIC_URL` and `ORBITS_S3_PUBLIC_ENDPOINT` are the https URLs.
- [ ] Mail: send one real verification mail with your provider (formats are tested against fakes only, docs/mail.md).
- [ ] Push: if you use APNs/FCM through a gateway, deliver one real push per platform; set `ORBITS_VAPID_SUBJECT` to
      a real `mailto:` or `https:` contact (Apple's Web Push rejects placeholders).
- [ ] Decide `ORBITS_OPEN_SIGNUP` and `ORBITS_OPEN_WORKSPACE_CREATION`.
- [ ] Scheduled `scripts/backup.sh` with off-site copies, and one test restore.
- [ ] `/metrics` scraped and alerts set.
- [ ] Sign in to the admin console (`/admin/`) as the first account and check the server stats. To keep it off the
      internet, block `/admin` at the proxy and reach it over a VPN; the API it uses stays reachable either way.
