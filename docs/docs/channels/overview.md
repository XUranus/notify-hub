---
sidebar_position: 1
---

# Channel Overview

Channels are the delivery backends that NotifyHub uses to push notifications to recipients. Each channel represents a connection to an external service -- an SMTP server for email, or an SMS provider API for text messages. NotifyHub abstracts all providers behind a unified adapter pattern so that switching or adding a delivery backend never requires changes to your application code.

## Architecture

The following diagram shows how a notification request flows through the channel layer:

```mermaid
flowchart TD
    A[Application / API Client] -->|POST /api/v1/send| B[Send API]
    B --> C{Channel specified?}
    C -->|Yes| D[Load channel by ID]
    C -->|No| E[Load default channel for type]
    D --> F[Load channel config]
    E --> F
    F --> G[Adapter Registry]
    G -->|type = email| H[Email Adapter<br/>lettre / SMTP]
    G -->|type = sms| I[SMS Adapter]
    I -->|provider = twilio| J[Twilio Provider]
    I -->|provider = aliyun| K[Aliyun SMS Provider]
    I -->|provider = tencent| L[Tencent Cloud SMS Provider]
    H --> M[External Service]
    J --> M
    K --> M
    L --> M
    M --> N[Delivery Result]
    N --> O[Store message record]
```

## Adapter Pattern

NotifyHub uses an **adapter registry** to decouple channel configuration from delivery logic. Every channel type implements a common adapter interface with two core methods:

| Method | Purpose |
|--------|---------|
| `send(message)` | Delivers a notification through the provider and returns a delivery result. |
| `test()` | Validates connectivity by performing a lightweight API call or handshake. Used when admins save or update a channel. |

### How it works

1. When the application starts, each adapter registers itself with the registry under a unique type key (e.g., `email`, `sms:twilio`, `sms:aliyun`, `sms:tencent`).
2. When a send request arrives, the service looks up the target channel in the database and passes its configuration JSON to the matching adapter.
3. The adapter constructs provider-specific API calls (e.g., SMTP envelope for email, REST/HMAC-signed request for SMS) and returns a standardized result.

```mermaid
classDiagram
    class Adapter {
        <<interface>>
        +send(message) DeliveryResult
        +test() TestResult
    }
    class EmailAdapter {
        +send(message) DeliveryResult
        +test() TestResult
    }
    class TwilioAdapter {
        +send(message) DeliveryResult
        +test() TestResult
    }
    class AliyunAdapter {
        +send(message) DeliveryResult
        +test() TestResult
    }
    class TencentAdapter {
        +send(message) DeliveryResult
        +test() TestResult
    }
    Adapter <|.. EmailAdapter
    Adapter <|.. TwilioAdapter
    Adapter <|.. AliyunAdapter
    Adapter <|.. TencentAdapter
```

## Credential Storage and Masking

Channel configurations are stored as JSON in the SQLite `channels` table. The application does **not** encrypt the config blob itself; instead, the admin API masks sensitive fields (keys containing `password`, `secret`, `key`, or `token`) with a four-character prefix followed by `****` (or `****` for short values) in list/get responses.

- API keys, passwords, and secrets are masked in admin API responses, but they exist in the SQLite database file.
- Protect the data directory with filesystem permissions and full-disk encryption, and secure database backups.
- Partial channel edits preserve stored secrets unless a non-masked value is explicitly supplied.

## Default Channel Behavior

Each channel type can have exactly one **default** channel, controlled by the `isDefault` flag in the database.

- When a send request does not explicitly specify a `channelId`, NotifyHub selects the default channel matching the requested `type` (email or sms).
- Setting a channel as default automatically unsets the previous default for that type.
- If no default channel exists for a type and no `channelId` is provided, the API returns an error.

:::tip
Mark your most reliable provider as the default. You can always override the choice per-request by passing `channelId` in the send payload.
:::

## Supported Channel Types

| Type | Provider(s) | Status | Adapter Key |
|------|-------------|--------|-------------|
| Email | SMTP (lettre) | Stable | `email` |
| SMS | Twilio | Stable | `sms:twilio` |
| SMS | Aliyun SMS | Stable | `sms:aliyun` |
| SMS | Tencent Cloud SMS | Stable | `sms:tencent` |
| Push | Self-hosted (SSE/WS/Poll) + FCM | Stable | `push` |

:::info Push channel works differently
Unlike Email and SMS which go through external provider APIs, the Push channel delivers messages directly through the NotifyHub server via SSE, WebSocket, or Poll connections. On Android, FCM provides an additional parallel delivery path. See [Push Channel](/channels/push) for the complete delivery architecture.
:::

## Database Schema

The `channels` table stores all registered channels:

| Column | Type | Description |
|--------|------|-------------|
| `id` | TEXT (UUID) | Primary key. Referenced by send requests as `channelId`. |
| `type` | TEXT | Channel type: `email` or `sms`. |
| `name` | TEXT | Human-readable label (e.g., "Production SMTP"). |
| `config` | TEXT | JSON object containing provider credentials (masked in admin API responses). |
| `enabled` | BOOLEAN | When `false`, the channel is skipped during send. |
| `isDefault` | BOOLEAN | Whether this channel is the default for its type. |
| `createdAt` | DATETIME | Timestamp of creation. |
| `updatedAt` | DATETIME | Timestamp of last modification. |

## Testing a Channel

Before using a channel in production, verify its connectivity with the admin test endpoint:

```bash
curl -X POST http://localhost:9527/api/admin/channels/{channelId}/test \
  -H "Authorization: Bearer <ADMIN_TOKEN>"
```

A successful response looks like:

```json
{
  "success": true,
  "message": "SMTP connection verified successfully",
  "latencyMs": 142
}
```

If the test fails, the response includes a diagnostic error:

```json
{
  "success": false,
  "error": "ECONNREFUSED: Connection refused to smtp.example.com:587",
  "latencyMs": 5003
}
```

:::note
The test endpoint calls the adapter's `test()` method, which performs a provider-specific health check -- for SMTP it opens and closes a connection, for SMS providers it validates credentials with a lightweight API call.
:::

## Channel Selection in the Send API

The default enabled channel for the requested type is selected automatically. For email and SMS, pass `channel` and `to` in the [Send API](/api/send):

```json
{
  "channel": "email",
  "to": "user@example.com",
  "subject": "Status",
  "body": "All systems operational."
}
```

The Send API resolves the default enabled channel of that type at enqueue time; sensitive fields are masked in admin API responses. If no enabled default exists for the type, delivery cannot proceed.
