# NotifyHub

Self-hosted notification push service with a unified API for email, SMS, and push notifications.

## Features

- **Email** — SMTP with multiple provider fallback
- **SMS** — Twilio, Aliyun, Tencent Cloud SMS
- **Push** — Real-time delivery via SSE, WebSocket, or long-polling
- **Desktop** — Tauri client with tray, multi-monitor window placement, notifications, and auto-reconnect
- **Android** — Native client with FCM background delivery
- **Reliability** — Retry with exponential backoff and dead letter queue
- **Admin Panel** — React web UI for channels, tokens, topics, and messages
- **CLI** — Rust CLI for sending and listening
- **Security** — JWT auth, bcrypt password hashing, dual JWT + API Key auth
- **Deployment** — Docker one-command setup
- **Attachments** — File upload/download with image preview
- **i18n** — English, Chinese, Japanese, Korean

## Architecture

- **Server:** Rust (Axum) + SQLite, with queue workers for delivery and retries.
- **Web:** React + Vite admin panel.
- **Desktop:** Tauri + Rust + React.
- **Android:** Kotlin + Jetpack Compose.
- **Push transports:** SSE, WebSocket, and long-polling fallback.

## Quick Start

### Docker (Recommended)

```bash
cd deploy
cp .env.docker .env
# Edit .env to configure ports, storage paths, and admin credentials
docker-compose up -d
```

Open `http://localhost:9527` and log in with `admin` / `admin123`.

| Variable | Default | Description |
|----------|---------|-------------|
| `PORT` | `9527` | Server listen port |
| `DB_PATH` | `notifyhub-data` | Database storage path |
| `LOG_PATH` | `notifyhub-logs` | Logs storage path |
| `ADMIN_USERNAME` | `admin` | Admin username |
| `ADMIN_PASSWORD` | `admin123` | Admin password |
| `JWT_SECRET` | *(required in Docker)* | JWT signing secret; use a strong random value |

See [deploy/README.md](deploy/README.md) for detailed deployment documentation.

### Manual Installation

**Prerequisites:** Rust 1.75+, pnpm 9+

```bash
# Build and start the server + CLI
cd crates
cargo build --release --workspace
./target/release/notifyhub-server

# Build the web admin panel
cd ../web
pnpm install && pnpm build
```

### Development

```bash
# Server (with hot-reload)
cd crates
cargo watch -x run

# Web admin (proxies API to :9527)
cd web
pnpm dev
```

## Usage

### Web Admin

Open `http://localhost:9527` (or `http://localhost:4321` in dev mode):

1. Configure an email/SMS channel
2. Create an API token
3. Send notifications via API or CLI
4. Install the desktop or Android client to receive push messages

### API

Send notifications via `POST /api/v1/send` using a JWT or API Key (`nfkey_...`):

```bash
curl -X POST http://localhost:9527/api/v1/send \
  -H "Authorization: Bearer nfkey_your_token_here" \
  -H "Content-Type: application/json" \
  -d '{
    "channel": "push",
    "to": "device-uuid",
    "subject": "Deploy Alert",
    "body": "**Build #1234** deployed successfully.",
    "tags": ["deploy", "production"],
    "priority": 80,
    "url": "https://dashboard.example.com/deploy/1234",
    "format": "markdown"
  }'
```

Request fields include `channel`, `to`, `subject`, `body`, `template`, `variables`, `tags`, `priority`, `url`, `format`, `attachment`, `idempotencyKey`, `scheduledAt`, and `delay`. Set `to` to `"*"` or `"__broadcast__"` for push broadcast.

### Topics

Topics group messages and support preset icons. Use `GET/POST/PUT/DELETE /api/v1/topic`; create from a preset with `forkFrom`, and send with `"channel": "push", "topic": "my-alerts"`.

### CLI

```bash
notifyhub-cli config set server http://localhost:9527
notifyhub-cli config set token nfkey_your_token_here

notifyhub-cli send --channel email --to user@example.com --body "Hello!"
notifyhub-cli send --channel push --to device-uuid \
  --subject "Alert" --body "CPU at 95%" \
  --tags alert cpu --priority 90 --format markdown

notifyhub-cli status 1
```

### Push Clients

**Desktop (Tauri):**
- SSE, WebSocket, and long-polling modes
- System tray with localized status/unread and monitor selection
- Resizable sidebar (`450–900px`) with free dragging, edge snapping, and multi-monitor placement
- Window placement persisted in `config.toml`
- Desktop notifications, image preview, backup/restore, auto-reconnect
- Incremental sync, lazy message bodies, and optimized SQLite storage

**Android:**
- SSE, WebSocket, and long-polling modes; FCM background delivery
- Material Design 3 UI, dark mode, and 4-language i18n
- Notification debouncing and grouping
- Keep-alive strategies (WorkManager, boot receiver, task removed)
- Room v5 with normalized icons, lazy body loading, and SQL-backed search/filter

## API Overview

| Method | Path | Description |
|--------|------|-------------|
| POST | `/api/v1/send` | Send a notification |
| POST | `/api/v1/send/batch` | Send multiple notifications |
| GET | `/api/v1/messages` | List messages |
| GET | `/api/v1/messages/:id` | Get message status |
| GET/POST/PUT/DELETE | `/api/v1/topic` | Manage topics |
| POST | `/api/auth/login` | Login and obtain JWT |
| POST | `/api/auth/register` | Register a user |
| GET | `/api/user/push/poll` | Poll push messages |
| GET | `/api/user/push/stream` | SSE push stream |
| GET | `/api/user/push/ws` | WebSocket push stream |
| POST | `/api/user/push/register` | Register a push client |
| POST | `/api/user/push/ack` | Acknowledge messages |
| GET | `/api/user/stats/overview` | Account statistics |
| CRUD | `/api/user/tokens` | Manage API tokens |
| CRUD | `/api/admin/channels` | Manage channels |
| CRUD | `/api/admin/templates` | Manage templates |
| CRUD | `/api/admin/users` | Manage users |

## Configuration

Server environment variables (or `.env`):

```env
PORT=9527
HOST=0.0.0.0
DATA_DIR=./data
DATABASE_URL=./data/notifyhub.db
JWT_SECRET=your-secret-key
CORS_ORIGIN=*
FCM_SERVICE_ACCOUNT_PATH=./firebase-service-account.json
```

## License

MIT
