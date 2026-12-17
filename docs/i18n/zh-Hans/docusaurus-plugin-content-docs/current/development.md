---
sidebar_position: 4
sidebar_label: '开发'
---

# 开发

本指南介绍 NotifyHub 的本地开发环境、项目结构、常用命令和约定。

## 开发环境

### 前置要求

- **Rust 1.75+**（通过 [rustup.rs](https://rustup.rs/) 安装）
- **Node.js 20+ 与 pnpm 9+**（Web 管理端与文档）
- **cargo-watch**（可选，Rust 热重载）

### 启动开发环境

```bash
git clone https://github.com/notifyhub/notifyhub.git
cd notifyhub

# 终端 1：Rust API 服务端（端口 9527）
cd crates
cargo watch -x run

# 终端 2：Web 管理端（端口 4321，代理到 9527）
cd web
pnpm install
pnpm dev
```

开发环境使用 `http://localhost:4321` 访问管理端；Vite 会代理 `/api`、`/uploads`、SSE 和 WebSocket 到后端 9527。

## 项目结构

| 组件 | 路径 | 语言 | 说明 |
|------|------|------|------|
| Server | `crates/server/` | Rust (Axum + sqlx) | API 服务端、SQLite、消息队列、Worker、渠道适配器 |
| Common | `crates/common/` | Rust | 共享类型、常量、Schema、错误类型 |
| CLI | `crates/cli/` | Rust | 命令行发送/监听工具 |
| Web | `web/` | TypeScript + React 18 | Vite + Tailwind + shadcn/ui 管理后台 |
| Desktop | `desktop/` | Rust + React 19 | Tauri 桌面客户端（托盘、通知、SSE/WS/Poll） |
| Android | `android/` | Kotlin | Jetpack Compose 原生客户端 + FCM |
| Docs | `docs/` | TypeScript | Docusaurus 文档站 |

`crates/` 是 Cargo workspace，成员为 `common`、`server`、`cli`。

## 常用命令

### Rust

```bash
cd crates

cargo run                         # 启动服务端
cargo watch -x run                # 热重载启动服务端
cargo test --workspace            # 运行测试
cargo check --workspace           # 检查编译
cargo build --release --workspace # 构建服务端和 CLI
cargo run --bin notifyhub-cli -- --help
```

### Web

```bash
cd web
pnpm install
pnpm dev
pnpm build
pnpm typecheck
```

### Desktop

```bash
cd desktop
cargo tauri dev     # 开发模式
cargo tauri build   # 构建发行版
```

## 添加渠道适配器

渠道发送逻辑位于 `crates/server/src/worker/channels.rs`。新增供应商时：

1. 在 `worker/channels.rs`（或 `worker/` 下的子模块）实现发送函数，例如 `send_myprovider`。
2. 在 `ChannelType` 分发逻辑中按 `provider` 增加匹配分支。
3. 在 `web/src/pages/Channels.tsx` 和对应表单组件中加入配置项与 i18n 文案。

## 添加 API 路由

1. 在 `crates/server/src/routes/` 新建模块，提供 `pub fn router() -> Router<AppState>`。
2. 在 `crates/server/src/routes/mod.rs` 中声明模块并 `.merge(myresource::router())`。
3. 使用 `AppError` 返回结构化错误；按权限选择 `AuthUser`、`DualAuth` 或显式 `require_admin`。
4. 在 `docs/docs/api/` 更新接口文档。

## 认证中间件

| 中间件 | 说明 | 适用场景 |
|--------|------|----------|
| `AuthUser` | 校验 JWT（含数据库用户存在性、角色、改密时间吊销检查） | 需要登录用户的接口 |
| `DualAuth` | 支持 JWT 或 API Token（检查 scopes、限流、IP 白名单、过期/禁用） | 公共 API |
| `extract_auth()` | 先读取 Authorization Header，再回退到 `?token=` | SSE/WS 长连接 |

## 代码约定

### Rust

- 使用 `rustfmt` 与 `clippy`。
- 使用 `serde(rename_all = "camelCase")` 序列化 JSON。
- 路由处理返回 `Result<Json<ApiResponse<T>>, AppError>`。
- 输入使用 `validator` 或显式校验；数据库变更通过 `crates/server/src/db/migrations.rs`。

### TypeScript

- 使用 ESM `import`/`export`；Web 与 Desktop UI 均使用 hooks 和函数组件。
- 所有用户可见文案必须放入 i18n 资源，不在组件中硬编码中文或英文。
- Web 类型检查：`cd web && pnpm typecheck`。

## 客户端开发要点

### Desktop（Tauri）

- `desktop/src/`：API 客户端、配置、SQLite 消息库、通知桥接、SSE/WS/Poll、托盘、i18n。
- `desktop/ui/`：React 19 界面（消息/主题/卡片视图、设置、撰写、快捷发送）。
- 支持连接模式切换、指数退避重连、401 自动重新登录并重新注册、启动积压 catch-up 汇总通知。
- 托盘和通知文案支持 `en`、`zh`、`ja`、`ko`。

### Android

- `android/app/src/main/java/com/notifyhub/client/`：数据层、Service（SSE/WS/Poll/FCM）、Compose UI。
- FCM 与自托管推送并行工作；客户端按消息 ID 去重。
- 支持通知防抖（3 秒静默，最长等待 10 秒）和本地化（`I18n.kt`）。

## 常见问题

- **Vite 代理**：确保 `web/vite.config.ts` 的 `/api` 代理开启 `ws: true`。
- **SQLite 锁**：不要在多个进程中同时以写模式打开同一个数据库。
- **JWT 失效**：未设置 `JWT_SECRET` 时每次重启都会生成新密钥；生产环境必须显式配置。
- **推送消息格式**：推送 JSON 使用 camelCase 字段；`tags` 是 JSON 字符串（如 `"[]"`），客户端反序列化为字符串再解析。
