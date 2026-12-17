---
sidebar_position: 8
title: VPS Deployment
description: Deploy NotifyHub on a VPS with Docker Compose or a native Rust binary and nginx.
---

# VPS Deployment

Deploy NotifyHub on a Linux VPS (Ubuntu 22.04+ / Debian 12+). The recommended path is Docker Compose with nginx; a native Rust binary + systemd is also supported.

## Prerequisites

- VPS with Ubuntu 22.04+ or Debian 12+ (min 1 GB RAM)
- Domain name pointed at your VPS IP
- Root or sudo access
- Ports 80 and 443 open
- Rust 1.88+ and Node.js 20+ (only for native builds)

## Option A: Docker Compose (Recommended)

```bash
sudo mkdir -p /opt/notifyhub
sudo chown "$USER":"$USER" /opt/notifyhub
git clone https://github.com/notifyhub/notifyhub.git /opt/notifyhub
cd /opt/notifyhub/deploy

cp .env.docker .env
# Edit .env: set NGINX_PORT, DB_PATH, and a strong JWT_SECRET
./deploy.sh
```

Only nginx is exposed (`NGINX_PORT`, default 80). The Rust backend listens internally on 9527. Data (SQLite database, uploads, optional FCM service account) persists under `DB_PATH` (default `/opt/notifyhub/data`). See the Docker deployment page for environment variables and backup details.

## Option B: Native Rust Binary + systemd

```bash
# Build server, CLI, and web frontend
cd /opt/notifyhub/crates
cargo build --release --bin notifyhub-server
cd ../web
corepack enable && pnpm install && pnpm build
```

Create `/opt/notifyhub/.env`:

```bash
PORT=9527
HOST=127.0.0.1
DATA_DIR=/opt/notifyhub/data
JWT_SECRET=$(openssl rand -hex 32)
CORS_ORIGIN=https://notifyhub.yourdomain.com
```

Create `/etc/systemd/system/notifyhub.service`:

```ini
[Unit]
Description=NotifyHub Notification Service
After=network.target

[Service]
Type=simple
User=notifyhub
WorkingDirectory=/opt/notifyhub
EnvironmentFile=/opt/notifyhub/.env
ExecStart=/opt/notifyhub/crates/target/release/notifyhub-server
Restart=on-failure
RestartSec=10

[Install]
WantedBy=multi-user.target
```

```bash
sudo systemctl daemon-reload
sudo systemctl enable --now notifyhub
```

## Nginx Reverse Proxy

Terminate TLS with nginx/certbot and proxy to the backend. Ensure SSE/WebSocket paths are not buffered:

```nginx
server {
    listen 80;
    server_name notifyhub.yourdomain.com;

    location / {
        proxy_pass http://127.0.0.1:9527;
        proxy_http_version 1.1;
        proxy_set_header Upgrade $http_upgrade;
        proxy_set_header Connection "upgrade";
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
        proxy_buffering off;
        proxy_read_timeout 3600s;
        client_max_body_size 10m;
    }
}
```

Then install Certbot and issue a certificate:

```bash
sudo apt-get install -y nginx certbot python3-certbot-nginx
sudo certbot --nginx -d notifyhub.yourdomain.com
```

The server health endpoint is `GET /api/health` (returns status and version).

## Backup Strategy

The data directory contains `notifyhub.db`, `uploads/`, and optionally `fcm-service-account.json`.

```bash
# Consistent SQLite backup while the server is running
sqlite3 /opt/notifyhub/data/notifyhub.db \
  ".backup '/opt/notifyhub/backups/notifyhub-$(date +%Y%m%d-%H%M%S).db'"

# Include uploads/FCM config in a full backup
tar czf /opt/notifyhub/backups/uploads-$(date +%Y%m%d).tar.gz -C /opt/notifyhub/data uploads
```

Add a cron job to keep the last 30 daily backups.

## Monitoring and Security

- Check `GET /api/health` from an external monitor.
- View logs with `docker compose logs -f` or `journalctl -u notifyhub -f` depending on the install method.
- Keep port 9527 bound to loopback or the Docker internal network; expose only nginx (80/443).
- Use a strong `JWT_SECRET`; changing it invalidates all existing JWTs.
- Protect the data directory; SQLite contains channel credentials and message data. Use restrictive permissions and full-disk encryption.
