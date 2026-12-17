---
sidebar_position: 7
title: Docker 部署
description: 使用 Docker 和 Docker Compose 部署 NotifyHub。
---

# Docker 部署

推荐使用 Docker Compose 部署 NotifyHub。`deploy/docker-compose.yml` 启动 nginx 反向代理和内部 Rust 后端服务。

## 快速开始

```bash
git clone https://github.com/notifyhub/notifyhub.git
cd notifyhub/deploy

cp .env.docker .env
# 设置强 JWT_SECRET，并按需修改端口和数据路径

# 构建前端、后端镜像并启动
./deploy.sh
```

默认公网入口为 `http://localhost:${NGINX_PORT:-80}`。只有 nginx 暴露公网端口；它把 `/api/*`、`/uploads/*`、SSE 和 WebSocket 请求代理到内部 `notifyhub-server:9527`。

## 部署结构

- **nginx**：提供构建后的 React/Vite 管理端静态文件，并反向代理 API/SSE/WebSocket/上传文件请求。
- **backend**：Rust `notifyhub-server`，在 `rust:1.88-bookworm` 阶段构建，运行于 `debian:bookworm-slim`；`/app/data` 挂载数据库、上传文件和可选 FCM 服务账号。
- **健康检查**：`GET /api/health`（返回 `status` 与 `version`）。

## 环境变量

在 `deploy/.env` 中配置（基于 `deploy/.env.docker`）：

```bash
NGINX_PORT=80
DB_PATH=/opt/notifyhub/data
JWT_SECRET=replace-with-a-strong-random-secret
FCM_SERVICE_ACCOUNT_PATH=/app/data/fcm-service-account.json
```

| 变量 | 必填 | 默认值 | 说明 |
|---|---|---|---|
| `NGINX_PORT` | 否 | `80` | nginx 暴露的公网端口 |
| `DB_PATH` | 否 | `/opt/notifyhub/data` | 宿主机数据目录，挂载到容器 `/app/data` |
| `JWT_SECRET` | Compose 部署必填 | 无 | JWT 签名密钥；未设置时 Compose 拒绝启动 |
| `FCM_SERVICE_ACCOUNT_PATH` | 否 | `/app/data/fcm-service-account.json` | 容器内 Firebase 服务账号 JSON 路径；不存在则禁用 FCM |
| `RUST_LOG` | 否 | `info` | Rust 服务日志级别 |

内部后端还支持 `PORT`、`HOST`、`DATA_DIR`、`DATABASE_URL`（默认 `${DATA_DIR}/notifyhub.db`）、`FCM_SERVICE_ACCOUNT_JSON` 和 `CORS_ORIGIN`。首次启动会自动创建管理员 `admin` / `admin123`，请立即修改密码。

:::warning
生产环境必须设置强 `JWT_SECRET`。若未设置，服务端会在每次启动时生成随机密钥，重启后所有 JWT 失效。
:::

## 数据持久化与备份

SQLite 数据库、上传文件和 FCM 凭据位于数据目录中（默认 `/app/data`，对应宿主机 `DB_PATH`）。

```bash
# 从运行中的容器复制数据库备份
docker cp notifyhub-server:/app/data/notifyhub.db ./backup-$(date +%Y%m%d).db

# 或者备份宿主机数据目录（含 uploads）
tar czf notifyhub-backup-$(date +%Y%m%d).tar.gz -C /opt/notifyhub/data .
```

也可以使用宿主机 bind mount：

```yaml
volumes:
  - ./data:/app/data
```

## HTTPS 反向代理

生产环境建议在 nginx 配置 TLS 证书。注意对 SSE 关闭代理缓冲并延长读取超时；仓库 `deploy/nginx.conf` 已包含推荐配置。

## 更新

```bash
cd notifyhub
git pull origin main
docker compose -f deploy/docker-compose.yml down
docker compose -f deploy/docker-compose.yml up -d --build
```

升级前请备份数据库并确认 `JWT_SECRET` 保持不变，否则所有现有 JWT 会失效。

## 故障排查

| 问题 | 检查项 |
|---|---|
| 容器立即退出 | `docker compose logs notifyhub-server` |
| 无法访问 | `docker compose ps`，确认端口映射和防火墙 |
| 数据库被锁 | 确保只运行一个后端容器实例 |
| 缺少环境变量 | 检查 `deploy/.env` 是否存在并设置了 `JWT_SECRET` |
