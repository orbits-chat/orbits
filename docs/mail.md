# Mail

What the server mails (docs/notifications.md D1-D3, F1): verification links, password reset links, security notices
and the unread digest. Without mail configured all of this is off: emails stay unverified and admins reset passwords.

## Providers

Pick one with `ORBITS_MAIL_PROVIDER`, and optionally a fallback with `ORBITS_MAIL_FALLBACK_*` (same variables, other
prefix), used when the primary still fails after three tries. `ORBITS_MAIL_FROM` is the sender, `Name <address>` or an
address, verified with your provider.

| Provider | `ORBITS_MAIL_PROVIDER` | Also set | Notes |
|---|---|---|---|
| SMTP | `smtp` | `ORBITS_MAIL_SMTP_HOST`, `_PORT` (587), `_USER`, `_PASSWORD`, `_SECURITY` (`starttls`, `tls`, `none`) | Any SMTP server: Google Workspace, Microsoft 365, Zoho, Fastmail, Postfix, and the SMTP endpoints of the providers below. The older `ORBITS_SMTP_*` still works |
| Resend | `resend` | `ORBITS_MAIL_API_KEY` | Sends an idempotency key |
| SendGrid | `sendgrid` | `ORBITS_MAIL_API_KEY`, `ORBITS_MAIL_REGION=eu` for EU data residency | |
| Mailgun | `mailgun` | `ORBITS_MAIL_API_KEY`, `ORBITS_MAIL_DOMAIN`, `ORBITS_MAIL_REGION=eu` for the EU region | |
| Postmark | `postmark` | `ORBITS_MAIL_API_KEY` (server token), `ORBITS_MAIL_STREAM` (default `outbound`) | |
| Amazon SES | `ses` | `ORBITS_MAIL_REGION`; `ORBITS_MAIL_API_KEY` + `ORBITS_MAIL_API_SECRET`, or the default AWS credential chain | SES v2 API via the AWS SDK |
| Brevo | `brevo` | `ORBITS_MAIL_API_KEY` | Formerly Sendinblue |
| Mailjet | `mailjet` | `ORBITS_MAIL_API_KEY`, `ORBITS_MAIL_API_SECRET` | |
| SparkPost | `sparkpost` | `ORBITS_MAIL_API_KEY`, `ORBITS_MAIL_REGION=eu` for the EU region | |
| Mailchimp Transactional | `mandrill` | `ORBITS_MAIL_API_KEY` | Per-recipient rejections count as failures |
| MailerSend | `mailersend` | `ORBITS_MAIL_API_KEY` | |
| Mailtrap | `mailtrap` | `ORBITS_MAIL_API_KEY` | Sending API |

`ORBITS_MAIL_ENDPOINT` overrides a provider's base URL (proxies, compatible services, tests). Missing or unknown
settings stop the server at startup. 429 and 5xx answers are retried with backoff; other errors fail at once. Keys and
message bodies are never logged.

Every mail has a plain-text and an HTML part. Request formats follow each provider's API documentation and are tested
against a fake server; none has been run against a live account yet.

Later: Microsoft Graph, Gmail API and Azure Communication Services (use SMTP for Microsoft 365 and Google Workspace
meanwhile), and bounce/complaint webhooks.

Example:

```sh
ORBITS_PUBLIC_URL=https://chat.example.com
ORBITS_MAIL_FROM="Example Chat <noreply@example.com>"
ORBITS_MAIL_PROVIDER=resend
ORBITS_MAIL_API_KEY=re_...
ORBITS_MAIL_FALLBACK_SMTP_HOST=smtp.example.com      # fallback provider: SMTP
ORBITS_MAIL_FALLBACK_SMTP_USER=noreply@example.com
ORBITS_MAIL_FALLBACK_SMTP_PASSWORD=...
```

## Templates

Built-in templates live in `server/src/main/resources/mail`. To customize, point `ORBITS_MAIL_TEMPLATES_DIR` at a
directory with files of the same names; each file you provide replaces one built-in, the rest stay. Every template is
parsed and rendered with sample values at startup, so a broken template stops the server, not a mail.

Mail goes out in the recipient's language (English, Korean, Japanese, German). Translations live in `mail/<locale>/`,
and overrides are per language: `ORBITS_MAIL_TEMPLATES_DIR/<locale>/<name>`, for English also
`ORBITS_MAIL_TEMPLATES_DIR/<name>` ([i18n.md](i18n.md)).

Branding without editing templates: `ORBITS_MAIL_PRODUCT_NAME` (default `orbits`), `ORBITS_MAIL_LOGO_URL` (shown
instead of the name), `ORBITS_MAIL_BRAND_COLOR` (default `#4a154b`).

| File | Used for |
|---|---|
| `layout.html`, `layout.txt` | The frame around every mail's body (`{{{content}}}`) |
| `<kind>.subject.txt`, `<kind>.txt`, `<kind>.html` | Subject, text body and HTML body per kind |

| Kind | Variables |
|---|---|
| `verify_email` | `link`, `hours` |
| `password_reset` | `link`, `handle` |
| `password_reset_done` | |
| `new_sign_in` | `handle`, `device`, `time` |
| `password_changed` | |
| `password_reset_by_admin` | |
| `digest` | `items` (a list of lines, e.g. "2 new messages in #ops") |
| `invite` | `link`, `workspace`, `inviter`, `expires` (date, UTC) |

Every template also gets `product_name`, `public_url`, `logo_url`, `brand_color`, and the layouts get `subject` and
`content`.

Syntax, a Mustache subset:

| Tag | Meaning |
|---|---|
| `{{name}}` | The value; HTML-escaped in `.html` templates |
| `{{{name}}}` | The value, unescaped (`content` in layouts, links in text mails) |
| `{{#name}}...{{/name}}` | Repeated for each list item (the item is `{{.}}`), or shown once if the value is non-empty |
| `{{^name}}...{{/name}}` | Shown if the value is empty or missing |
| `{{! note }}` | A comment |

A section tag alone on its line removes that line from the output.
