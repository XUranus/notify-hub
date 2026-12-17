---
sidebar_position: 8
title: VPS 部署
description: 使用 Docker Compose 或原生 Rust 二进制 + nginx 在 VPS 上部署 NotifyHub。
---

# VPS 部署

在 Linux VPS（Ubuntu 22.04+ / Debian 12+）上部署 NotifyHub。推荐使用 Docker Compose + nginx；也支持原生 Rust 二进制 + systemd。

## 前置要求

- Ubuntu 22.04+ 或 Debian 12+，至少 1 GB 内存
- 域名解析到 VPS IP
- root 或 sudo 权限
- 开放 80/443 端口
- 原生构建需要 Rust 1.88+ 与 Node.js 20+

## 方案 A：Docker Compose（推荐）

```bash
sudo mkdir -p /opt/notifyhub
sudo chown "$USER":"$USER" /opt/notifyhub
git clone https://github.com/notifyhub/notifyhub.git /opt/notifyhub
cd /opt/notifyhub/deploy

cp .env.docker .env
# 编辑 .env：设置 NGINX_PORT、DB_PATH、强 JWT_SECRET
./deploy.sh
```

只有 nginx 暴露公网端口（`NGINX_PORT`，默认 80）；Rust 后端仅监听内部 9527。SQLite、上传文件和可选 FCM 服务账号保存在 `DB_PATH`（默认 `/opt/notifyhub/data`）。

## 方案 B：原生 Rust 二进制 + systemd

```bash
# 构建服务端与前端
cd /opt/notifyhub/crates
cargo build --release --bin notifyhub-server
cd ../web
corepack enable && pnpm install && pnpm build
```

创建 `/opt/notifyhub/.env`：

```bash
PORT=9527
HOST=127.0.0.1
DATA_DIR=/opt/notifyhub/data
JWT_SECRET=$(openssl rand -hex 32)
CORS_ORIGIN=https://notifyhub.yourdomain.com
```

创建 `/etc/systemd/system/notifyhub.service`：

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

## Nginx 反向代理

使用 nginx/certbot 终止 TLS，并确保 SSE/WebSocket 不被代理缓冲：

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

```bash
sudo apt-get install -y nginx certbot python3-certbot-nginx
sudo certbot --nginx -d notifyhub.yourdomain.com
```

健康检查端点为 `GET /api/health`。

## 备份策略

数据目录包含 `notifyhub.db`、`uploads/` 和可选的 `fcm-service-account.json`：

```bash
sqlite3 /opt/notifyhub/data/notifyhub.db \
  ".backup '/opt/notifyhub/backups/notifyhub-$(date +%Y%m%d-%H%M%S).db'"

tar czf /opt/notifyhub/backups/uploads-$(date +%Y%m%d).tar.gz -C /opt/notifyhub/data uploads
```

建议配置 cron 定期备份并保留最近 30 天。

## 监控与安全

- 通过外部监控探测 `GET /api/health`。
- Docker 使用 `docker compose logs -f`；systemd 使用 `journalctl -u notifyhub -f`。
- 仅通过 nginx（80/443）对外暴露；不要把 9527 直接暴露到公网。
- 使用强 `JWT_SECRET`；修改后所有现有 JWT 失效。
- SQLite 中包含渠道凭据和消息数据，请使用严格文件权限、全盘加密和安全备份保护数据目录。
