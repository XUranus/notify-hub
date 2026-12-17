---
title: User API
sidebar_position: 2
description: "User-specific operations: messages, tokens, stats, attachments, topics, push clients."
---

import Tabs from '@theme/Tabs';
import TabItem from '@theme/TabItem';

# User API

The User API provides endpoints for authenticated users to manage their own resources: messages, API tokens, statistics, attachments, topics, and push clients.

## Base URL

```text
http://<your-host>:9527/api/user
```

## Authentication

All User API endpoints require a **JWT** token in the `Authorization` header:

```text
Authorization: Bearer <jwt-token>
```

JWTs are obtained through the [Auth API](#auth) endpoints.

- **Expiry:** 24 hours (web panel) or 90 days (client tokens)
- **Roles:** `admin` (sees all resources) or `user` (sees own resources only)

:::note
Admin users can access all resources through these endpoints. Regular users can only access their own resources.
:::

---

## Auth

### Login (Client)

<span className="method-badge method-post">POST</span> `/api/auth/login`

Authenticate with email/username and password. Returns a JWT token suitable for client applications (Android, Desktop, CLI).

**Request Body:**

| Field             | Type     | Required | Description                    |
| ----------------- | -------- | -------- | ------------------------------ |
| `emailOrUsername` | `string` | Yes      | Email or username.             |
| `password`        | `string` | Yes      | Account password.              |

**Response -- 200 OK:**

```json
{
  "success": true,
  "data": {
    "token": "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9...",
    "user": {
      "id": 1,
      "email": "user@example.com",
      "username": "user",
      "role": "user"
    }
  }
}
```

### Register

<span className="method-badge method-post">POST</span> `/api/auth/register`

Create a new user account.

**Request Body:**

| Field      | Type     | Required | Description                        |
| ---------- | -------- | -------- | ---------------------------------- |
| `email`    | `string` | Yes      | Email address (must be unique).    |
| `password` | `string` | Yes      | Password (minimum 6 characters).   |

### Change Password

<span className="method-badge method-post">POST</span> `/api/auth/change-password`

Change the password of the currently authenticated user. Requires JWT authentication. After a successful change, previously issued JWTs for this user are rejected based on `password_changed_at`.

**Request Body:**

| Field             | Type     | Required | Description                  |
| ----------------- | -------- | -------- | ---------------------------- |
| `currentPassword` | `string` | Yes      | Current password.            |
| `newPassword`     | `string` | Yes      | New password (minimum 6 characters). |

---

## Messages

### List Messages

<span className="method-badge method-get">GET</span> `/api/user/messages`

Retrieve a paginated list of your messages.

**Query Parameters:**

| Parameter  | Type     | Default | Description                                       |
| ---------- | -------- | ------- | ------------------------------------------------- |
| `page`     | `number` | `1`     | Page number (1-based).                            |
| `pageSize` | `number` | `50`    | Items per page (max 500).                         |
| `status`   | `string` | --      | Filter by status: `queued`, `sending`, `sent`, `delivered`, `failed`, `dead`. |
| `topic`    | `string` | --      | Filter by topic ID.                               |
| `channel`  | `string` | --      | Filter by channel type: `email`, `sms`, `push`.   |
| `search`   | `string` | --      | Case-insensitive search over ID, subject, body, and recipient. |
| `from`     | `number` | --      | Inclusive lower bound on `createdAt` (Unix seconds). |
| `to`       | `number` | --      | Exclusive upper bound on `createdAt` (Unix seconds). |

**Response -- 200 OK:**

```json
{
  "success": true,
  "data": {
    "items": [
      {
        "id": "msg-uuid-1",
        "channelType": "push",
        "toAddress": "device-uuid",
        "subject": "Hello",
        "body": "World",
        "status": "sent",
        "createdAt": 1719849600
      }
    ],
    "total": 150,
    "page": 1,
    "pageSize": 50
  }
}
```

### Get Message

<span className="method-badge method-get">GET</span> `/api/user/messages/{id}`

Retrieve a single message by ID. Non-admin users can only retrieve their own messages.

### Export Messages

<span className="method-badge method-get">GET</span> `/api/user/messages/export`

Export the authenticated user's messages (up to 10,000 rows) using the same filters as List Messages: `status`, `topic`, `channel`, `search`, `from`, and `to`.

### Delete All Messages

<span className="method-badge method-delete">DELETE</span> `/api/user/messages/all`

Delete all messages and push-message rows belonging to the authenticated user. Returns counts:
`{ "deleted_messages": N, "deleted_push_messages": M }`.

---

## Token Management

API tokens are used by applications to authenticate with the [Send API](./send). Each token has scopes, rate limits, and optional IP whitelisting.

### List Tokens

<span className="method-badge method-get">GET</span> `/api/user/tokens`

Retrieve your API tokens. Admin users see all tokens; regular users see only their own. Token values are returned to the authenticated owner/admin, so treat them as secrets.

**Response -- 200 OK:**

```json
{
  "success": true,
  "data": [
    {
      "id": 1,
      "name": "Production App",
      "token": "nfkey_aBcDeFgHiJkLmNoPqRsTuVwXyZ012345",
      "scopes": ["email", "sms"],
      "rateLimit": 100,
      "ipWhitelist": null,
      "enabled": true,
      "lastUsedAt": 1719849600000,
      "createdAt": 1719800000000
    }
  ]
}
```

### Create Key

<span className="method-badge method-post">POST</span> `/api/user/tokens`

Create a new API key (maximum 5 keys per user).

**Request Body:**

| Field         | Type       | Required | Description                                                   |
| ------------- | ---------- | -------- | ------------------------------------------------------------- |
| `name`        | `string`   | Yes      | Human-readable name (1-100 characters).                       |
| `scopes`      | `string[]` | No       | Array of channel types. Default: `["email", "sms", "push"]`. |
| `rateLimit`   | `number`   | No       | Max requests per minute. Default: `100`. Range: 1-2^32-1.   |
| `ipWhitelist` | `string[]` | No       | Array of allowed IP addresses/CIDR ranges. Empty or null means no restriction. |
| `expiresIn`   | `string`   | No       | `1d`, `7d`, `30d`, `365d`, or `never`. Default: `never`.     |

### Generate Client Token

<span className="method-badge method-post">POST</span> `/api/user/tokens/generate-client-token`

Generate a JWT token for client applications (Android, Desktop). The token has a 90-day expiry.

### Get Token

<span className="method-badge method-get">GET</span> `/api/user/tokens/{id}`

Retrieve a single token with its **full value**.

### Update Token

<span className="method-badge method-put">PUT</span> `/api/user/tokens/{id}`

Update token settings. All fields are optional.

### Delete Token

<span className="method-badge method-delete">DELETE</span> `/api/user/tokens/{id}`

Permanently delete an API token.

### Rotate Token

<span className="method-badge method-post">POST</span> `/api/user/tokens/{id}/rotate`

Generate a new token value for an existing token. The old value is invalidated immediately; the key's metadata and expiry are retained.

---

## Topics

### List Topics

<span className="method-badge method-get">GET</span> `/api/user/topics`

Retrieve your topics with pagination and search.

**Query Parameters:**

| Parameter | Type     | Default | Description                          |
| --------- | -------- | ------- | ------------------------------------ |
| `limit`   | `number` | `50`    | Items per page (max 200).           |
| `offset`  | `number` | `0`     | Offset for pagination.              |
| `search`  | `string` | --      | Search by name or display name.     |

### Create Topic

<span className="method-badge method-post">POST</span> `/api/user/topics`

Create a new topic, optionally forking from an existing one.

**Request Body:**

| Field         | Type     | Required | Description                    |
| ------------- | -------- | -------- | ------------------------------ |
| `name`        | `string` | Yes      | Unique topic name.             |
| `displayName` | `string` | No       | Human-readable display name.   |
| `description` | `string` | No       | Topic description.             |
| `icon`        | `string` | No       | Icon URL or data URI.          |
| `forkFrom`    | `string` | No       | Source topic ID to fork from. Copies displayName, description, and icon unless overridden. |

### Get Topic

<span className="method-badge method-get">GET</span> `/api/user/topics/{id}`

### Update Topic

<span className="method-badge method-put">PUT</span> `/api/user/topics/{id}`

**Request Body:** All fields optional — `name`, `displayName`, `description`, `icon`.

### Delete Topic

<span className="method-badge method-delete">DELETE</span> `/api/user/topics/{id}`

### Fork Topic

<span className="method-badge method-post">POST</span> `/api/user/topics/{id}/fork`

Create a new topic by forking from an existing topic. Copies the source topic's icon. `displayName` and `description` can be overridden.

**Request Body:**

| Field         | Type     | Required | Description                    |
| ------------- | -------- | -------- | ------------------------------ |
| `name`        | `string` | Yes      | New topic name (must be unique). |
| `displayName` | `string` | No       | Override display name.          |
| `description` | `string` | No       | Override description.           |

---

## Push Clients

### Register Push Client

<span className="method-badge method-post">POST</span> `/api/user/push/register`

Register or update a push client device.

**Request Body:**

| Field       | Type     | Required | Description                    |
| ----------- | -------- | -------- | ------------------------------ |
| `uuid`      | `string` | Yes      | Device UUID.                   |
| `name`      | `string` | No       | Device name.                   |
| `os`        | `string` | No       | Operating system.              |
| `arch`      | `string` | No       | CPU architecture.              |
| `desktop`   | `string` | No       | Desktop environment.           |
| `appVersion`| `string` | No       | App version.                   |
| `deviceType`| `string` | No       | `phone` or `tablet` on Android. Non-Android clients are recorded as `desktop`. |
| `fcmToken`  | `string` | No       | Firebase Cloud Messaging token.|

### Update Push Client

<span className="method-badge method-patch">PATCH</span> `/api/user/push/client`

Update push client name or FCM token.

### Ack Messages

<span className="method-badge method-post">POST</span> `/api/user/push/ack`

Acknowledge delivered push messages so they won't be re-delivered.

### Poll Messages

<span className="method-badge method-get">GET</span> `/api/user/push/poll`

Long-poll for undelivered push messages.

### Stream Messages (SSE)

<span className="method-badge method-get">GET</span> `/api/user/push/stream`

Server-Sent Events stream for real-time push delivery. Requires `?uuid=<device-uuid>` and either `Authorization` header or `?token=<jwt>`.

### WebSocket

<span className="method-badge method-get">GET</span> `/api/user/push/ws`

WebSocket connection for real-time push delivery. Requires `?uuid=<device-uuid>` and `?token=<jwt>`.

### List Push Clients

<span className="method-badge method-get">GET</span> `/api/user/push/clients`

List your registered push clients.

### Delete Push Client

<span className="method-badge method-delete">DELETE</span> `/api/user/push/clients/{uuid}`

Delete one of your push clients by UUID.

---

## Clients

### List Clients

<span className="method-badge method-get">GET</span> `/api/user/clients`

List your registered push clients (same as List Push Clients).

---

## Statistics

### Overview Statistics

<span className="method-badge method-get">GET</span> `/api/user/stats/overview`

Get aggregate message statistics. Admin users see instance-wide stats; regular users see their own.

**Response -- 200 OK:**

```json
{
  "success": true,
  "data": {
    "totalMessages": 15234,
    "sentMessages": 14800,
    "failedMessages": 434,
    "queuedMessages": 12,
    "successRate": 97.15,
    "messagesLast24h": 523,
    "messagesLast7d": 3412
  }
}
```

### Daily Statistics

<span className="method-badge method-get">GET</span> `/api/user/stats/daily`

Get per-day message counts for the last 7 days.

### Channel Statistics

<span className="method-badge method-get">GET</span> `/api/user/stats/channels`

Get message counts grouped by channel type.

### Recent Messages

<span className="method-badge method-get">GET</span> `/api/user/stats/recent`

Get the 10 most recent messages.

---

## Attachments

### List Attachments

<span className="method-badge method-get">GET</span> `/api/user/attachments`

List your uploaded attachments with pagination.

### Get Attachment Stats

<span className="method-badge method-get">GET</span> `/api/user/attachments/stats`

Get storage usage statistics.

### Batch Delete Attachments

<span className="method-badge method-post">POST</span> `/api/user/attachments/batch-delete`

Delete multiple attachments by ID.

### Delete Attachment

<span className="method-badge method-delete">DELETE</span> `/api/user/attachments/{id}`

Delete a single attachment.

### Download Attachment

<span className="method-badge method-get">GET</span> `/api/user/attachments/{id}/download`

Download an attachment file.

---

## User Settings

### Get Settings

<span className="method-badge method-get">GET</span> `/api/user/settings`

Get the current user's settings.

### Update Settings

<span className="method-badge method-put">PUT</span> `/api/user/settings`

Update the current user's settings.
