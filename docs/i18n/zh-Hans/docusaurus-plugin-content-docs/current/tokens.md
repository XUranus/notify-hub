---
sidebar_position: 6
title: API Keys
description: 管理用于 NotifyHub API 认证的 API Key。
---

# API Keys

每个对 NotifyHub 公共 API 的请求都需要一个 Bearer Token。Key 控制谁能发送通知、能使用哪些渠道以及发送速率。

## Key 结构

```text
nfkey_a1b2c3d4e5f6g7h8i9j0k1l2m3n4o5p6
```

| 部分 | 说明 |
|---|---|
| `nfkey_` | 固定前缀，标识该 Key 为 NotifyHub Key |
| `a1b2c3...o5p6` | 32 位 nanoid 字符串（URL 安全，密码学随机生成） |

每个 Key 携带以下元数据：

| 字段 | 类型 | 说明 |
|---|---|---|
| `id` | number | Key 内部 ID |
| `name` | string | 人类可读的标签名称 |
| `token` | string | Bearer Key 值（已认证的所有者/管理员可通过令牌接口获取） |
| `scopes` | string[] | 该 Key 可使用的渠道类型：`email`、`sms`、`push` |
| `rateLimit` | number | 每分钟最大请求数（滑动窗口） |
| `ipWhitelist` | string[] \| null | 允许的来源 IP 或 CIDR 网段；为空/null 表示不限制 |
| `enabled` | boolean | Key 是否启用 |
| `lastUsedAt` | number \| null | 上次 API 调用的 Unix 时间戳 |
| `createdAt` | number | 创建时间的 Unix 时间戳 |

每个用户最多可创建 **5 个 API Key**。创建时可通过 `expiresIn` 设置过期时间，可选值为 `1d`、`7d`、`30d`、`365d` 或 `never`（默认 `never`）。创建响应会返回 `expiresAt`（Unix 时间戳，或非过期 Key 为 `null`）。

## 创建 Key

### 通过管理界面

1. 登录 NotifyHub 管理面板。
2. 在侧边栏中点击 **API Keys**。
3. 点击 **Create Key**。
4. 配置名称、作用域、速率限制和可选的过期时间。
5. **将 Key 复制到密钥管理器** -- 所有者/管理员可通过已认证接口再次查看 Key 值，因此必须将其视为敏感凭据。

### 通过 API

```bash
curl -X POST http://localhost:9527/api/user/tokens \
  -H "Authorization: Bearer <your-jwt>" \
  -H "Content-Type: application/json" \
  -d '{
    "name": "Production Backend",
    "scopes": ["email", "sms"],
    "rateLimit": 120,
    "expiresIn": "30d"
  }'
```

响应：

```json
{
  "success": true,
  "data": {
    "id": 4,
    "name": "Production Backend",
    "token": "nfkey_x9y8z7w6v5u4t3s2r1q0p9o8n7m6l5k4",
    "scopes": ["email", "sms"],
    "rateLimit": 120,
    "expiresAt": 1734739200
  }
}
```

:::warning
请将 API Key 视为敏感凭据。所有者/管理员可通过已认证的令牌接口和管理界面获取 Key 值；请安全保存，泄露后立即轮换或吊销。
:::

## Key 作用域

作用域（scopes）控制 Key 可以发送的渠道类型。

| 作用域 | 允许的渠道 |
|---|---|
| `email` | 仅邮件 |
| `sms` | 仅短信 |
| `push` | 仅推送通知 |

按需组合作用域：

```json
{ "scopes": ["email", "push"] }
```

如果请求尝试通过 Key 作用域之外的渠道发送，API 将返回 `403 Forbidden`。

## 速率限制

每个 Key 都有基于滑动窗口算法的每分钟速率限制。超出限制时，API 返回 `429 Too Many Requests` 并附带 `Retry-After` 头。批量发送会按批次中的每条消息分别扣减配额，不能绕过每分钟限制。

```text
Rate Limit: 60 requests/minute

00:00:00 - Request 1  ✅
00:00:01 - Request 2  ✅
...
00:00:59 - Request 60 ✅
00:01:00 - Request 61 ❌ 429 Too Many Requests
```

### 如何选择速率限制

| 使用场景 | 建议限制 |
|---|---|
| 单个后端服务 | 60-120 次/分钟 |
| CI/CD 流水线 | 30 次/分钟 |
| 高并发事务型 | 300+ 次/分钟 |
| 测试/开发环境 | 10-20 次/分钟 |

## IP 白名单

配置 IP 白名单后，API 仅接受来自匹配 IP 或 CIDR 网段的请求。其他 IP 将收到 `403 Forbidden`。

```json
{ "ipWhitelist": ["203.0.113.10", "192.168.1.0/24", "2001:db8::/32"] }
```

空数组或 `null` 表示不限制 IP，支持 IPv4/IPv6 精确地址和 CIDR 前缀。

:::tip
对于具有静态 IP 的生产环境后端服务，建议使用 IP 白名单。开发环境下可留空。
:::

## 按用户 Key 隔离

Key 归属于创建它的用户：

- **普通用户** 仅能看到和管理自己的 Key。
- **管理员用户** 可以看到所有用户的 Key。

```mermaid
graph LR
    subgraph Admin View
        A[Admin] --> T1[Key: Web App]
        A --> T2[Key: Mobile Backend]
        A --> T3[Key: CI Pipeline]
    end
    subgraph User View
        U1[User: web-team] --> T1
        U2[User: mobile-team] --> T2
    end
```

## 安全最佳实践

1. **绝不要在客户端代码中暴露 Key。** 请将 Key 保存在后端。
2. **使用环境变量** 存储 Key。
3. **为每个服务创建独立的 Key**，以便于撤销。
4. **设置严格的速率限制** -- 从低值开始，按需增加。
5. **为生产环境 Key 启用 IP 白名单。**
6. **定期轮换 Key。**
7. **监控 `lastUsedAt`**，留意异常活动。

## 在 API 请求中使用 Key

### curl

```bash
curl -X POST http://localhost:9527/api/v1/send \
  -H "Authorization: Bearer nfkey_your_token_here" \
  -H "Content-Type: application/json" \
  -d '{
    "channel": "email",
    "to": "user@example.com",
    "subject": "Hello",
    "body": "This is a test notification."
  }'
```

### JavaScript

```typescript
const NOTIFYHUB_TOKEN = process.env.NOTIFYHUB_TOKEN;

async function sendNotification(to: string, subject: string, body: string) {
  const response = await fetch("http://localhost:9527/api/v1/send", {
    method: "POST",
    headers: {
      Authorization: `Bearer ${NOTIFYHUB_TOKEN}`,
      "Content-Type": "application/json",
    },
    body: JSON.stringify({ channel: "email", to, subject, body }),
  });

  if (response.status === 429) {
    const retryAfter = response.headers.get("Retry-After");
    throw new Error(`Rate limited. Retry after ${retryAfter} seconds.`);
  }

  return response.json();
}
```

### Python

```python
import os, requests

NOTIFYHUB_TOKEN = os.environ["NOTIFYHUB_TOKEN"]

def send_notification(to: str, subject: str, body: str) -> dict:
    resp = requests.post(
        "http://localhost:9527/api/v1/send",
        headers={"Authorization": f"Bearer {NOTIFYHUB_TOKEN}"},
        json={"channel": "email", "to": to, "subject": subject, "body": body},
    )
    if resp.status_code == 429:
        raise Exception(f"Rate limited. Retry after {resp.headers.get('Retry-After')}s.")
    resp.raise_for_status()
    return resp.json()
```

## 管理 Key

| 操作 | 方法 | 端点 | 认证方式 |
|---|---|---|---|
| 列出 Key | GET | `/api/user/tokens` | JWT（管理员查看全部，普通用户查看自己的） |
| 创建 Key | POST | `/api/user/tokens` | JWT |
| 获取 Key | GET | `/api/user/tokens/:id` | JWT（所有者或管理员） |
| 更新 Key | PUT | `/api/user/tokens/:id` | JWT（所有者或管理员） |
| 轮换 Key | POST | `/api/user/tokens/:id/rotate` | JWT（所有者或管理员） |
| 删除 Key | DELETE | `/api/user/tokens/:id` | JWT（所有者或管理员） |

轮换 Key 会立即替换令牌值，旧值立即失效。未启用的 Key 返回 `403 Forbidden`（`token is disabled`），过期的 Key 返回 `401 Unauthorized`（`token has expired`）。
