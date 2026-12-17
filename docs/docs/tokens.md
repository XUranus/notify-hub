---
sidebar_position: 6
title: API Keys
description: Manage API keys for authenticating with the NotifyHub API.
---

# API Keys

Every request to the NotifyHub public API requires a bearer token. Keys control who can send notifications, which channels they can use, and how fast they can send.

## Key Structure

```text
nfkey_a1b2c3d4e5f6g7h8i9j0k1l2m3n4o5p6
```

| Part | Description |
|---|---|
| `nfkey_` | Fixed prefix identifying it as a NotifyHub key |
| `a1b2c3...o5p6` | 32-character nanoid string (URL-safe, cryptographically random) |

Each key carries the following metadata:

| Field | Type | Description |
|---|---|---|
| `id` | number | Internal token ID |
| `name` | string | Human-readable label |
| `token` | string | Bearer key value (returned to its owner/admin by authenticated token endpoints) |
| `scopes` | string[] | Channel types this key may use: `email`, `sms`, `push` |
| `rateLimit` | number | Max requests per minute (sliding window) |
| `ipWhitelist` | string[] \| null | Allowed source IPs or CIDR ranges; empty/null means no restriction |
| `enabled` | boolean | Whether the key is active |
| `lastUsedAt` | number \| null | Unix timestamp of the last API call |
| `createdAt` | number | Unix timestamp of creation |

Each user can create at most **5 API keys**. Keys can optionally expire; the creation request
accepts `expiresIn` with values `1d`, `7d`, `30d`, `365d`, or `never` (default: `never`).
The creation response includes `expiresAt` as a Unix timestamp, or `null` for non-expiring keys.

## Creating Keys

### Via Admin UI

1. Log in to the NotifyHub dashboard.
2. Go to **API Keys** in the sidebar.
3. Click **Create Key**.
4. Configure name, scopes, rate limit, and optional expiry.
5. **Copy the key to a secret manager** — authenticated owners/admins can view token values again, so treat them as sensitive credentials.

### Via API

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

Response:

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
Treat API keys as secrets. Token values are available to the owner/admin through authenticated token endpoints and the management UI. Store them securely, and rotate or revoke them immediately if exposed.
:::

## Key Scopes

Scopes control which channel types a key can send through.

| Scope | Allowed channels |
|---|---|
| `email` | Email only |
| `sms` | SMS only |
| `push` | Push notifications only |

Combine scopes as needed:

```json
{ "scopes": ["email", "push"] }
```

If a request tries to send through a channel not in the key's scopes, the API returns `403 Forbidden`.

## Rate Limiting

Each key has a per-minute rate limit enforced with a sliding window algorithm. When exceeded, the API returns `429 Too Many Requests` with a `Retry-After` header. Batch sends reserve one unit per message in the batch, so a batch cannot bypass the per-minute quota.

```text
Rate Limit: 60 requests/minute

00:00:00 - Request 1  ✅
00:00:01 - Request 2  ✅
...
00:00:59 - Request 60 ✅
00:01:00 - Request 61 ❌ 429 Too Many Requests
```

### Choosing a Rate Limit

| Use case | Suggested limit |
|---|---|
| Single backend service | 60–120 req/min |
| CI/CD pipeline | 30 req/min |
| High-volume transactional | 300+ req/min |
| Testing / development | 10–20 req/min |

## IP Whitelisting

When configured, the API only accepts requests from matching IPs or CIDR ranges. All others receive `403 Forbidden`.

```json
{ "ipWhitelist": ["203.0.113.10", "192.168.1.0/24", "2001:db8::/32"] }
```

An empty array or `null` means no IP restriction. Both IPv4 and IPv6 exact addresses and CIDR prefixes are supported.

:::tip
Use IP whitelisting for production backend services with static IPs. For development, leave it empty.
:::

## Per-User Key Isolation

Keys are scoped to the user who created them:

- **Regular users** see and manage only their own keys.
- **Admin users** see all keys across all users.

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

## Security Best Practices

1. **Never expose keys in client-side code.** Keep them on your backend.
2. **Use environment variables** to store keys.
3. **Create one key per service** for easy revocation.
4. **Set tight rate limits** — start low, increase as needed.
5. **Enable IP whitelisting** for production keys.
6. **Rotate keys periodically.**
7. **Monitor `lastUsedAt`** for unexpected activity.

## Using Keys in API Requests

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

## Managing Keys

| Action | Method | Endpoint | Auth |
|---|---|---|---|
| List keys | GET | `/api/user/tokens` | JWT (admin sees all, user sees own) |
| Create key | POST | `/api/user/tokens` | JWT |
| Get key | GET | `/api/user/tokens/:id` | JWT (owner or admin) |
| Update key | PUT | `/api/user/tokens/:id` | JWT (owner or admin) |
| Rotate key | POST | `/api/user/tokens/:id/rotate` | JWT (owner or admin) |
| Delete key | DELETE | `/api/user/tokens/:id` | JWT (owner or admin) |

Rotating a key replaces its value immediately; the old value stops working right away. A disabled key (`enabled: false`) returns `403 Forbidden` (`token is disabled`), and an expired key returns `401 Unauthorized` (`token has expired`).
