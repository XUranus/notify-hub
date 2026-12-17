---
sidebar_position: 2
title: 快速开始
description: 安装、配置并发送第一条通知
---

# 快速开始

本指南帮助你在 5 分钟内启动 NotifyHub 并发送第一条通知。

## 前置要求

- Rust 1.75+（通过 [rustup.rs](https://rustup.rs/) 安装）
- Node.js 20+ 与 pnpm 9+（构建 Web 管理端）
- SQLite（Rust 二进制已通过 bundled SQLite 编译，无需单独安装）

## 安装

```bash
git clone https://github.com/notifyhub/notifyhub.git
cd notifyhub

# 构建服务端和 CLI
cd crates
cargo build --release --workspace

# 构建 Web 管理端
cd ../web
pnpm install
pnpm build
```

构建产物：
- `crates/target/release/notifyhub-server` — API 服务端
- `crates/target/release/notifyhub-cli` — CLI 工具
- `web/dist/` — Web 管理端静态文件

## 配置

在 `crates/` 目录创建 `.env`：

```env
PORT=9527
HOST=0.0.0.0
DATA_DIR=./data
JWT_SECRET=请替换为强随机字符串
CORS_ORIGIN=*
```

生产环境必须设置显式 `JWT_SECRET`；若留空，服务端每次启动都会生成随机密钥，导致已有 JWT 全部失效。

## 启动

```bash
cd crates
./target/release/notifyhub-server
```

开发模式下，在另一个终端启动 Vite 管理端（端口 4321，代理 API 到 9527）：

```bash
cd web
pnpm dev
```

打开 `http://localhost:4321`（生产环境直接访问服务端页面），使用首次启动自动创建的管理员账号登录：

| 字段 | 值 |
|------|-----|
| 用户名 | `admin` |
| 密码 | `admin123` |

请首次登录后立即修改默认密码。

## 第一次发送

### 1. 创建 API 令牌

在管理后台进入 API Keys 页面创建令牌，或通过 API 创建：

```bash
# 登录获取 JWT（/api/auth/login 同时支持邮箱或用户名）
JWT=$(curl -s -X POST http://localhost:9527/api/auth/login \
  -H "Content-Type: application/json" \
  -d '{"emailOrUsername":"admin","password":"admin123"}' \
  | jq -r '.data.token')

# 创建 API 令牌（最多 5 个/用户）
curl -s -X POST http://localhost:9527/api/user/tokens \
  -H "Authorization: Bearer $JWT" \
  -H "Content-Type: application/json" \
  -d '{"name":"my-app","scopes":["email","sms","push"],"expiresIn":"30d"}'
```

响应中的令牌以 `nfkey_` 开头。请将其保存到密钥管理器。

### 2. 创建邮件渠道

在管理后台「渠道管理」页面添加 SMTP 渠道，或调用管理 API：

```bash
curl -s -X POST http://localhost:9527/api/admin/channels \
  -H "Authorization: Bearer $JWT" \
  -H "Content-Type: application/json" \
  -d '{
    "type": "email",
    "name": "我的 SMTP",
    "config": {
      "host": "smtp.gmail.com",
      "port": 587,
      "secure": false,
      "username": "your-email@gmail.com",
      "password": "your-app-password",
      "fromAddress": "your-email@gmail.com"
    }
  }'
```

渠道配置以 JSON 形式存储在 SQLite 中；管理 API 响应会对密码等敏感字段做掩码。请保护数据目录和备份。

### 3. 发送通知

```bash
curl -X POST http://localhost:9527/api/v1/send \
  -H "Authorization: Bearer nfkey_your_token_here" \
  -H "Content-Type: application/json" \
  -d '{
    "channel": "email",
    "to": "recipient@example.com",
    "subject": "Hello from NotifyHub",
    "body": "这是一条测试通知！"
  }'
```

响应：

```json
{
  "success": true,
  "data": {
    "messageId": "550e8400-e29b-41d4-a716-446655440000",
    "status": "queued"
  }
}
```

## Docker 快速启动

```bash
git clone https://github.com/notifyhub/notifyhub.git
cd notifyhub/deploy
cp .env.docker .env
# 编辑 .env：设置 JWT_SECRET、NGINX_PORT、DB_PATH
./deploy.sh
```

默认通过 nginx 暴露 `http://localhost:${NGINX_PORT:-80}`，API 代理到内部 Rust 后端 9527。
