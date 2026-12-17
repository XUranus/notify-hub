---
sidebar_position: 3
sidebar_label: '架构'
---

# 架构

本文档介绍 NotifyHub 的系统架构、数据库模型、消息生命周期以及核心设计决策。适用于希望了解系统内部工作原理或计划进行扩展的开发者。

## 整体架构

NotifyHub 是一个包含多个 Rust crate、React 管理端、桌面端、Android 端和文档站点的 monorepo：

```mermaid
flowchart TB
    subgraph Clients
        Web[React Admin Dashboard]
        CLI[CLI Tool]
        Ext[External Applications]
    end

    subgraph Server ["API Server (Axum)"]
        API[REST API Routes]
        Auth[Auth Middleware]
        Queue[Message Queue]
        Worker[Background Worker]
    end

    subgraph Storage
        SQLite[(SQLite DB)]
    end

    subgraph Providers
        SMTP[SMTP Server]
        Twilio[Twilio API]
        Aliyun[Aliyun SMS API]
        Tencent[Tencent SMS API]
    end

    Web -->|JWT Auth| API
    CLI -->|API Key| API
    Ext -->|API Key| API
    API --> Auth
    Auth --> Queue
    Queue --> SQLite
    SQLite --> Worker
    Worker --> SMTP
    Worker --> Twilio
    Worker --> Aliyun
    Worker --> Tencent
```

## 请求流程

当客户端发送通知时，请求在消息送达前会经过多个阶段：

```mermaid
sequenceDiagram
    participant Client
    participant API as Axum API
    participant Auth as Auth Middleware
    participant Queue as Queue Manager
    participant DB as SQLite
    participant Worker as Queue Worker
    participant Adapter as Channel Adapter
    participant Provider as External Provider

    Client->>API: POST /api/v1/send
    API->>Auth: Validate API key
    Auth->>Auth: Check scopes, rate limit, IP whitelist
    Auth-->>API: Key valid
    API->>Queue: enqueue(message)
    Queue->>DB: INSERT INTO messages
    Queue-->>API: { messageId, status: "queued" }
    API-->>Client: 200 OK

    Note over Worker,DB: Background polling (every 1s)
    Worker->>DB: UPDATE ... RETURNING (atomic claim)
    DB-->>Worker: Claimed messages
    Worker->>DB: Get channel config (decrypted)
    Worker->>Adapter: adapter.send(config, payload)
    Adapter->>Provider: HTTP/SMTP request
    Provider-->>Adapter: Response
    Adapter-->>Worker: SendResult

    alt Success
        Worker->>DB: UPDATE status = 'sent'
    else Failure (retries remaining)
        Worker->>DB: UPDATE status = 'failed', nextRetryAt = ...
    else Failure (max retries exceeded)
        Worker->>DB: UPDATE status = 'dead'
    end
```

## 消息生命周期

每条消息都会经历一个从创建到终态的状态机：

```mermaid
stateDiagram-v2
    [*] --> queued : enqueue()
    queued --> sending : Worker claims batch
    sending --> sent : Delivery succeeded
    sending --> failed : Delivery error (retries left)
    sending --> dead : Delivery error (max retries exceeded)
    failed --> sending : Retry (nextRetryAt reached)
    failed --> dead : Max retries exceeded
    sent --> delivered : Provider confirms delivery
    sent --> [*]
    delivered --> [*]
    dead --> [*]
    dead --> queued : Manual retry
```

| 状态 | 说明 |
|--------|-------------|
| `queued` | 消息正在等待处理。 |
| `sending` | Worker 已认领该消息，正在尝试投递。 |
| `sent` | 消息已成功交给服务提供商。 |
| `delivered` | 服务提供商已确认最终送达（并非所有提供商都支持）。 |
| `failed` | 投递失败，将按照退避策略进行重试。 |
| `dead` | 所有重试次数已耗尽，需要人工介入。 |

### 重试策略

失败的消息会以指数退避（exponential backoff）方式进行重试：

| 尝试次数 | 延迟 | 累计等待时间 |
|---------|-------|-----------------|
| 1 | 1 秒 | 1s |
| 2 | 5 秒 | 6s |
| 3 | 30 秒 | 36s |
| 4 | 5 分钟 | ~5.5 min |
| 5 | 30 分钟 | ~35.5 min |

经过 5 次失败尝试后，消息将进入死信队列（dead letter queue，`status = 'dead'`）。您可以通过管理面板或 API 手动重试死信消息。

## 数据库模型

NotifyHub 使用 SQLite 配合 Rust sqlx。数据库以 WAL（Write-Ahead Logging，预写日志）模式运行，以获得更好的并发读取性能。

### 实体关系图

```mermaid
erDiagram
    users {
        integer id PK
        text email UK
        text username
        text password "argon2/bcrypt hash"
        text role "admin | user"
        integer password_changed_at "revokes older JWTs"
        timestamp created_at
    }

    api_tokens {
        integer id PK
        integer user_id FK
        text name
        text token UK "nfkey_ prefixed"
        text scopes "JSON array"
        integer rate_limit "requests/min"
        text ip_whitelist "JSON array or null"
        boolean enabled
        timestamp last_used_at
        timestamp created_at
    }

    channels {
        integer id PK
        text type "email | sms"
        text name
        text config "JSON configuration (secrets in DB)"
        boolean enabled
        boolean is_default
        timestamp created_at
        timestamp updated_at
    }

    templates {
        integer id PK
        text name UK
        text channel_type
        text subject
        text body "{{variable}} syntax"
        text variables "JSON descriptions"
        timestamp created_at
    }

    messages {
        text id PK "UUID"
        integer user_id FK
        text channel_type
        integer channel_id FK
        text to_address
        text subject
        text body
        integer template_id FK
        text template_vars "JSON"
        text status "queued|sending|sent|delivered|failed|dead"
        integer retry_count
        integer max_retries
        timestamp next_retry_at
        text error_message
        text idempotency_key "unique per (user_id, key)"
        timestamp scheduled_at
        timestamp sent_at
        timestamp created_at
        text tags "JSON 数组"
        integer priority "0-99"
        text url "可选链接"
        text attachment "JSON {name,url?,data?}"
        text format "text|markdown|html|json"
    }

    users ||--o{ api_tokens : "owns"
    users ||--o{ messages : "sends"
    channels ||--o{ messages : "delivers"
    templates ||--o{ messages : "renders"
```

### 表说明

**users** -- 存储管理员和普通用户账户。密码使用 argon2/bcrypt 哈希；`password_changed_at` 用于拒绝改密前签发的旧 JWT。`role` 字段控制访问权限：`admin` 可管理渠道、令牌、模板和用户；`user` 只能访问自己的资源。

**api_tokens** -- 用于公共发送 API 的 API 令牌。每个令牌拥有一组作用域（可发送的渠道类型）、速率限制（每分钟请求数）以及可选的 IP 白名单。令牌以 `nfkey_` 为前缀。

**channels** -- 渠道配置（SMTP 服务器、短信服务提供商凭证）。`config` 字段以 JSON 形式存储在 SQLite 中；管理 API 响应会将敏感字段掩码为 `prefix****`。请通过文件系统权限、磁盘加密和备份保护数据库文件。每个渠道有一个 `type`（email、sms），并可标记为其类型的默认渠道。

**templates** -- 可复用的消息模板。`body` 字段支持 `{{variable}}` 语法，并可设置默认值（`{{name | default:"Guest"}}`）。模板按渠道类型进行作用域划分。

**messages** -- 消息队列表。消息插入时 `status = 'queued'`，由 Worker 原子认领（atomic claim），并沿生命周期状态流转。每条消息可携带扩展元数据：`tags`（JSON 标签数组）、`priority`（0--99，数值越高优先处理）、`url`（关联链接）、`attachment`（JSON 对象，包含文件名和 URL 或 Base64 数据）以及 `format`（正文渲染提示：text、markdown、html、json）。对 `status`、`createdAt` 和 `nextRetryAt` 建立的索引可保持 Worker 轮询查询的高效性。

## 目录结构

```
notifyhub/
├── crates/
│   ├── common/                # 共享类型、常量、Schema、错误类型
│   ├── server/                # Axum API 服务端、SQLite/sqlx、Worker、渠道适配器
│   └── cli/                   # Rust CLI（send / status / listen / config）
├── web/                       # React 18 + Vite 管理后台
├── desktop/                   # Tauri 2 桌面端（Rust 后端 + React 19 UI）
├── android/                   # Kotlin + Jetpack Compose + FCM 客户端
├── docs/                      # Docusaurus 文档站（en / zh-Hans）
└── deploy/                    # Dockerfile、docker-compose、nginx 配置
```

## 核心设计决策

### SQLite 作为队列和数据库

NotifyHub 使用单个 SQLite 数据库同时存储应用数据和消息队列。这消除了对独立消息中间件（如 Redis、RabbitMQ）的需求，并将部署简化为单进程 + 单数据文件。

WAL 模式下的 SQLite 能高效处理并发读取。Worker 仅在认领消息和更新状态时使用写事务，将锁竞争降至最低。

### 原子消息认领

Worker 使用 `UPDATE ... RETURNING` 模式认领消息。该模式在单条语句中原子地将消息从 `queued`（或重试到期的 `failed`）转换为 `sending`，即使有多个 Worker 运行也能防止重复处理：

```sql
UPDATE messages
SET status = 'sending'
WHERE id IN (
    SELECT id FROM messages
    WHERE status = 'queued'
       OR (status = 'failed' AND next_retry_at <= ?)
    ORDER BY created_at
    LIMIT 10
)
AND (status = 'queued' OR status = 'failed')
RETURNING *
```

`WHERE` 子句中对 `status` 的双重检查用于防止子查询与更新之间的竞态条件。

### 渠道凭证存储与掩码

渠道配置（SMTP 密码、API 密钥）以 JSON 形式存储在 SQLite 数据库中。应用不会加密该配置数据块；管理 API 在列表/详情响应中将敏感字段（键名包含 `password`、`secret`、`key`、`token`）掩码为四字符前缀加 `****`（短值为 `****`）。请使用严格的文件权限、全盘加密和安全备份保护数据目录。

### 内存速率限制

速率限制使用基于每个 API 令牌的内存滑动窗口。速度快，足以满足单实例部署需求。速率限制按令牌配置（默认：每分钟 100 次请求），在请求到达处理器之前执行。

:::note
如果您将 NotifyHub 扩展到多个实例，则需要将内存速率限制器替换为共享存储（例如 Redis）。当前设计假设为单进程运行。
:::

### 模板变量语法

模板引擎使用 `{{variable}}` 双花括号语法，支持可选的默认值：

```
Hello {{name | default:"Guest"}}, your order #{{orderId}} is ready.
```

未提供且没有默认值的变量将保持原样（`{{variableName}}`），方便在调试时发现未解析的占位符。
