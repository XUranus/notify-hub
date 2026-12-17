---
sidebar_position: 7
title: Docker Deployment
description: Deploy NotifyHub with Docker and Docker Compose.
---

# Docker Deployment

The fastest way to run NotifyHub is with Docker. A single `docker compose up` starts the full stack.

## Quick Start

```bash
# Clone the repository
git clone https://github.com/notifyhub/notifyhub.git
cd notifyhub/deploy

# Create your environment file
cp .env.docker .env
# Set JWT_SECRET and review ports/paths in .env

# Build the web frontend, backend image, and start nginx + backend
./deploy.sh
```

The default public endpoint is `http://localhost:${NGINX_PORT:-80}`. Nginx proxies `/api/*` and `/uploads/*` to the internal Rust backend on port 9527; only nginx exposes a public port.

## Docker Build

The deployment uses a **two-service Compose stack**:

- **`nginx`**: serves the built React/Vite frontend and reverse-proxies API/SSE/WebSocket/upload requests to the backend.
- **`backend`**: Rust `notifyhub-server` binary built in a `rust:1.88-bookworm` builder stage and run on `debian:bookworm-slim` with `/app/data` mounted for SQLite, uploads, and FCM credentials.

Dev dependencies and Rust build artifacts are not included in the final backend image. The server health check is `GET /api/health`.

## docker-compose.yml

The repository's `deploy/docker-compose.yml` defines an internal backend and a public nginx reverse proxy, with a named/he host data path for SQLite and uploads. See `deploy/README.md` for the full deployment matrix and nginx behavior.

## Environment Variables

Create `.env` in `deploy/` (based on `deploy/.env.docker`):

```bash
NGINX_PORT=80
DB_PATH=/opt/notifyhub/data
JWT_SECRET=replace-with-a-strong-random-secret
FCM_SERVICE_ACCOUNT_PATH=/app/data/fcm-service-account.json
```

| Variable | Required | Default | Description |
|---|---|---|---|
| `NGINX_PORT` | No | `80` | Public-facing port exposed by nginx |
| `DB_PATH` | No | `/opt/notifyhub/data` | Host directory mounted at `/app/data` for SQLite DB, uploads, and FCM credentials |
| `JWT_SECRET` | Yes in Compose | none | Secret for signing JWTs; Compose refuses to start without it |
| `FCM_SERVICE_ACCOUNT_PATH` | No | `/app/data/fcm-service-account.json` | Optional Firebase service-account JSON path (inside container); unset/absent disables FCM |
| `RUST_LOG` | No | `info` | Rust server log filter |

The internal backend also supports `PORT`, `HOST`, `DATA_DIR`, `DATABASE_URL` (SQLite file path, default `${DATA_DIR}/notifyhub.db`), `FCM_SERVICE_ACCOUNT_JSON`, and `CORS_ORIGIN`. The default admin account is created on first run as `admin` / `admin123`; change the password immediately.

:::warning
Set a strong `JWT_SECRET` in production. If unset, the server generates a random secret on startup, invalidating all JWTs after each restart.
:::

## Volume Mounting

The `notifyhub-data` volume maps to `/app/data` inside the container where SQLite lives.

```yaml
volumes:
  - notifyhub-data:/app/data
```

### Backing Up

```bash
# Copy the database out of the container
docker cp notifyhub-server:/app/data/notifyhub.db ./backup-$(date +%Y%m%d).db
```

### Bind Mount Alternative

```yaml
volumes:
  - ./data:/app/data
```

## SSL/TLS with Reverse Proxy

For production, put nginx in front that terminates TLS.

```nginx
server {
    listen 443 ssl http2;
    server_name notifyhub.yourdomain.com;

    ssl_certificate /etc/letsencrypt/live/notifyhub.yourdomain.com/fullchain.pem;
    ssl_certificate_key /etc/letsencrypt/live/notifyhub.yourdomain.com/privkey.pem;

    add_header Strict-Transport-Security "max-age=63072000" always;

    location / {
        proxy_pass http://127.0.0.1:9527;
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
    }

    # Uploaded files (images, PDFs, etc.)
    location /uploads/ {
        proxy_pass http://127.0.0.1:9527;
        proxy_set_header Host $host;
        proxy_cache_valid 200 1d;
    }
}
```

## Health Check

```http
GET /api/health
```

Returns `200 OK` with `{ "success": true, "data": { "status": "ok", "version": "..." } }`.

## Updating

```bash
cd notifyhub
git pull origin main
docker compose -f deploy/docker-compose.yml down
docker compose -f deploy/docker-compose.yml up -d --build
```

The SQLite database, uploads, and FCM credentials live under `DATA_DIR` (default `/app/data`) and persist across upgrades.

:::tip
Back up before upgrading:
```bash
docker cp notifyhub-server:/app/data/notifyhub.db ./pre-upgrade-backup.db
```
:::

## Troubleshooting

| Problem | Check |
|---|---|
| Container exits immediately | `docker compose logs notifyhub` |
| Cannot connect | `docker compose ps`, check port mapping |
| Database locked | Ensure only one container is running |
| Missing env vars | Check `.env` file exists and has all required values |
