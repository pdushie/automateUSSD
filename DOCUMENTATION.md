# UssdAutomator — Complete Documentation

## Table of Contents

1. [Architecture Overview](#1-architecture-overview)
2. [Android Embedded HTTP Server](#2-android-embedded-http-server)
   - 2.1 [Configuration](#21-configuration)
   - 2.2 [Endpoints](#22-endpoints)
   - 2.3 [Authentication](#23-authentication)
   - 2.4 [Request / Response Schemas](#24-request--response-schemas)
   - 2.5 [Error Callbacks (Webhooks)](#25-error-callbacks-webhooks)
3. [Relay Server](#3-relay-server)
   - 3.1 [How It Works](#31-how-it-works)
   - 3.2 [Environment Variables](#32-environment-variables)
   - 3.3 [HTTP Endpoints](#33-http-endpoints)
   - 3.4 [WebSocket Device Protocol](#34-websocket-device-protocol)
   - 3.5 [Request / Response Schemas](#35-request--response-schemas)
   - 3.6 [Error Handling & Timeouts](#36-error-handling--timeouts)
4. [Setting Up the Relay Server](#4-setting-up-the-relay-server)
   - 4.1 [Local Development](#41-local-development)
   - 4.2 [Docker](#42-docker)
   - 4.3 [Deploying to Railway](#43-deploying-to-railway)
   - 4.4 [Deploying to Render](#44-deploying-to-render)
   - 4.5 [Deploying to Fly.io](#45-deploying-to-flyio)
5. [Connecting the Android App to the Relay](#5-connecting-the-android-app-to-the-relay)
6. [Web UIs](#6-web-uis)
   - 6.1 [Device Web UI (served by the Android app)](#61-device-web-ui-served-by-the-android-app)
   - 6.2 [Relay Web UI (served by the relay server)](#62-relay-web-ui-served-by-the-relay-server)
7. [React Native Bridge API](#7-react-native-bridge-api)
8. [USSD Execution Internals](#8-ussd-execution-internals)
9. [Permissions Reference](#9-permissions-reference)
10. [Security Considerations](#10-security-considerations)
11. [Troubleshooting](#11-troubleshooting)

---

## 1. Architecture Overview

```
  External caller (curl, webhook, web UI)
            │
            │ HTTPS  POST /run-ussd
            ▼
  ┌─────────────────────┐
  │   Relay Server      │  Node.js · express + ws
  │   (cloud / VPS)     │
  └─────────┬───────────┘
            │ WSS  /device?secret=…&deviceId=…
            │  (persistent, auto-reconnect)
            ▼
  ┌─────────────────────┐
  │  Android Device     │  React Native + Kotlin
  │  UssdAutomator APK  │
  │                     │
  │  ┌───────────────┐  │
  │  │ RelayClient   │  │  OkHttp WebSocket client
  │  └───────┬───────┘  │
  │          │           │
  │  ┌───────▼───────┐  │
  │  │ UssdExecutor  │  │  TelephonyManager.sendUssdRequest()
  │  └───────────────┘  │
  │                     │
  │  ┌───────────────┐  │
  │  │  UssdServer   │  │  NanoHTTPD — local LAN access
  │  └───────────────┘  │
  └─────────────────────┘
```

There are **two independent ways** to trigger USSD execution:

| Method | Scope | Component |
|---|---|---|
| Local HTTP endpoint | Same Wi-Fi / LAN | `UssdServer` (NanoHTTPD, port configurable) |
| Relay (internet) | Anywhere | `RelayClient` → Relay Server → external caller |

Both methods share the same `UssdExecutor` for actual USSD execution.

---

## 2. Android Embedded HTTP Server

The Android app runs an embedded HTTP server using **NanoHTTPD**. It is reachable on the local network (same Wi-Fi) on a user-configured port (default `8080`).

### 2.1 Configuration

Start/stop is controlled from the app's **HTTP Endpoint** card:

| Field | Default | Description |
|---|---|---|
| Port | `8080` | TCP port NanoHTTPD binds to. Must be 1024–65535. |
| API Token | _(blank)_ | When set, every API request must include `X-Api-Token: <token>`. Leave blank to disable auth. |

The base URL while running is displayed in the app: `http://<device-IP>:<port>`.

### 2.2 Endpoints

#### `GET /`

Returns the built-in web UI (`webui/index.html` from assets).

- **Auth required:** No
- **Response:** `text/html`

---

#### `GET /status`

Health check. Confirms the server is alive.

- **Auth required:** Yes (if token configured)
- **Response:** `200 OK`

```json
{
  "status": "ok",
  "service": "UssdAutomator"
}
```

---

#### `POST /run-ussd`

Execute a USSD sequence on the device.

- **Auth required:** Yes (if token configured)
- **Content-Type:** `application/json`

**Request body:**

```json
{
  "ussdCode":    "*123#",
  "sequence":    ["1", "2", "3"],
  "repeatCount": 1,
  "simSlot":     -1,
  "callbackUrl": "https://your-server.com/webhook"
}
```

**Response — success (`200 OK`):**

```json
{
  "success":     true,
  "ussdCode":    "*123#",
  "repeatCount": 1,
  "responses": [
    { "success": true, "response": "Welcome. Press 1 for balance." },
    { "success": true, "response": "Your balance is $5.00." }
  ]
}
```

**Response — partial failure (`200 OK`):**

```json
{
  "success":     false,
  "ussdCode":    "*123#",
  "repeatCount": 1,
  "error":       "USSD request failed. Code: -1",
  "failedAtRun": 1,
  "failedAtStep": 2,
  "responses": [
    { "success": true,  "response": "Welcome. Press 1 for balance." },
    { "success": true,  "response": "Enter your PIN." },
    { "success": false, "response": "USSD request failed. Code: -1" }
  ]
}
```

### 2.3 Authentication

When `API Token` is configured:

```
X-Api-Token: your-secret-token
```

The token is validated by simple string equality. The web UI (`GET /`) is **always** served without auth.

Unauthorized requests receive:

```json
HTTP 401 Unauthorized
{
  "error": "Invalid or missing X-Api-Token header."
}
```

### 2.4 Request / Response Schemas

#### POST /run-ussd — Request fields

| Field | Type | Required | Default | Description |
|---|---|---|---|---|
| `ussdCode` | string | **Yes** | — | USSD code to dial, e.g. `*123#` |
| `sequence` | string[] | No | `[]` | Ordered follow-up inputs sent after each carrier menu prompt |
| `repeatCount` | integer | No | `1` | Number of times to run the full sequence. Clamped to 1–100. |
| `simSlot` | integer | No | `-1` | SIM slot index. `-1` = system default, `0` = SIM 1, `1` = SIM 2 |
| `callbackUrl` | string | No | — | URL that receives a `POST` webhook when a step fails |

#### responses[] — item fields

| Field | Type | Description |
|---|---|---|
| `success` | boolean | Whether this USSD step received a valid carrier response |
| `response` | string | Raw carrier response text, or error description on failure |

#### Error fields (only present when `success: false`)

| Field | Type | Description |
|---|---|---|
| `error` | string | Human-readable description of the failure |
| `failedAtRun` | integer | 1-based run index that first failed |
| `failedAtStep` | integer | 1-based step index within the failing run. `0` = the initial USSD dial failed |

### 2.5 Error Callbacks (Webhooks)

When `callbackUrl` is included in the request body and a USSD step fails, the server sends a `POST` to that URL with the following payload:

```json
{
  "event":        "ussd_error",
  "ussdCode":     "*123#",
  "failedAtRun":  1,
  "failedAtStep": 2,
  "error":        "USSD request failed. Code: -1",
  "responses": [
    { "success": true,  "response": "Welcome." },
    { "success": false, "response": "USSD request failed. Code: -1" }
  ],
  "timestamp":    1713340800000
}
```

Headers sent with the webhook:

```
Content-Type: application/json; charset=utf-8
User-Agent: UssdAutomator/1.0
```

The webhook is fire-and-forget; delivery failures are silently ignored and do not affect the HTTP response.

---

## 3. Relay Server

The relay server is a Node.js (Express + `ws`) process deployed to the cloud. It acts as a broker: external callers send HTTP requests to the relay, and the relay forwards them over a persistent WebSocket to the connected Android device.

### 3.1 How It Works

```
Caller → POST /run-ussd (HTTP)
           ↓
  Relay assigns requestId, forwards as ussd_request (WS) to device
           ↓
  Device executes USSD, sends ussd_response (WS) back
           ↓
  Relay resolves the pending HTTP request, returns JSON to caller
```

- The relay supports **multiple named devices** simultaneously via `deviceId`.
- Each HTTP request blocks for up to **120 seconds** waiting for the device response.
- If the device disconnects mid-flight, all its pending requests are immediately rejected.

### 3.2 Environment Variables

| Variable | Required | Default | Description |
|---|---|---|---|
| `DEVICE_SECRET` | **Yes** | — | Shared secret that the Android app must supply when opening its WebSocket connection. Use a strong random string (≥ 32 characters). |
| `API_TOKEN` | No | _(blank)_ | When set, all HTTP API callers must include `X-Api-Token: <token>`. Leave blank to disable HTTP auth. |
| `PORT` | No | `3000` | TCP port the relay listens on. |

Copy `.env.example` to `.env` before running locally:

```bash
cp relay/.env.example relay/.env
```

Example `.env`:

```
DEVICE_SECRET=aBcDeFgHiJkLmNoPqRsTuVwXyZ123456
API_TOKEN=my-external-caller-token
PORT=3000
```

### 3.3 HTTP Endpoints

#### `GET /`

Returns the relay web UI (`public/index.html`).

- **Auth required:** No
- **Response:** `text/html`

---

#### `GET /status`

Lists all known device connections.

- **Auth required:** Yes (if `API_TOKEN` set)
- **Response:** `200 OK`

```json
{
  "status":  "ok",
  "service": "UssdAutomator Relay",
  "devices": [
    { "deviceId": "default", "connected": true  },
    { "deviceId": "phone2",  "connected": false }
  ]
}
```

---

#### `POST /run-ussd`

Execute a USSD sequence on a connected device.

- **Auth required:** Yes (if `API_TOKEN` set)
- **Content-Type:** `application/json`
- **Timeout:** 120 seconds

**Request body:**

```json
{
  "ussdCode":    "*123#",
  "sequence":    ["1", "2"],
  "repeatCount": 1,
  "simSlot":     -1,
  "deviceId":    "default",
  "callbackUrl": "https://your-server.com/webhook"
}
```

**Response — success (`200 OK`):** _(identical to direct device response)_

```json
{
  "type":        "ussd_response",
  "requestId":   "a1b2c3d4-…",
  "success":     true,
  "ussdCode":    "*123#",
  "responses": [
    { "success": true, "response": "Your balance is $5.00." }
  ]
}
```

**Response — device not connected (`503 Service Unavailable`):**

```json
{
  "success": false,
  "error":   "No device connected. Ensure the app is running and connected to the relay."
}
```

**Response — timed out (`504 Gateway Timeout`):**

```json
{
  "success": false,
  "error":   "Request timed out (120 s). The USSD sequence may still be running on the device."
}
```

### 3.4 WebSocket Device Protocol

The Android app connects to the relay at:

```
wss://<relay-host>/device?secret=<DEVICE_SECRET>&deviceId=<deviceId>
```

| Query parameter | Required | Default | Description |
|---|---|---|---|
| `secret` | **Yes** | — | Must match `DEVICE_SECRET` on the server. Connection is closed with code `4001` if wrong. |
| `deviceId` | No | `default` | Logical name for this device. Allows the relay to manage multiple phones. |

If a device reconnects with the same `deviceId`, the older connection is closed (`1001 Replaced`).

**Messages sent by relay → device:**

```json
{
  "type":        "ussd_request",
  "requestId":   "a1b2c3d4-…",
  "ussdCode":    "*123#",
  "sequence":    ["1", "2"],
  "repeatCount": 1,
  "simSlot":     -1
}
```

**Messages sent by device → relay:**

```json
{
  "type":        "ussd_response",
  "requestId":   "a1b2c3d4-…",
  "success":     true,
  "ussdCode":    "*123#",
  "responses": [
    { "success": true, "response": "Balance: $5.00" }
  ]
}
```

Or on failure:

```json
{
  "type":        "ussd_response",
  "requestId":   "a1b2c3d4-…",
  "success":     false,
  "error":       "USSD request failed. Code: -1",
  "failedAtRun": 1,
  "failedAtStep": 0,
  "ussdCode":    "*123#",
  "responses":   []
}
```

**Heartbeat (device → relay):**

```json
{ "type": "ping" }
```

Relay replies:

```json
{ "type": "pong" }
```

OkHttp also sends automatic WebSocket `PING` frames every 25 seconds to keep the connection alive through NAT and load balancers.

### 3.5 Request / Response Schemas

#### POST /run-ussd — Request fields

| Field | Type | Required | Default | Description |
|---|---|---|---|---|
| `ussdCode` | string | **Yes** | — | USSD code to dial |
| `sequence` | string[] | No | `[]` | Follow-up menu inputs |
| `repeatCount` | integer | No | `1` | How many full runs. Clamped to 1–100 on device. |
| `simSlot` | integer | No | `-1` | `-1` = default SIM, `0` = first slot, `1` = second slot |
| `deviceId` | string | No | `"default"` | Target device identifier |
| `callbackUrl` | string | No | — | Webhook for failure notification |

### 3.6 Error Handling & Timeouts

| Scenario | Relay Behaviour |
|---|---|
| Wrong `DEVICE_SECRET` | WebSocket closed with code `4001`. Android app stops reconnecting. |
| Device disconnects during request | HTTP request immediately fails with `"Device disconnected while request was in flight."` |
| No device connected | `503` returned immediately |
| Device takes > 120 s | `504` returned; USSD may still complete on device |
| `callbackUrl` set + failure | Relay POSTs webhook; failures are fire-and-forget |

---

## 4. Setting Up the Relay Server

### 4.1 Local Development

**Prerequisites:** Node.js ≥ 18

```bash
cd relay
cp .env.example .env
# Edit .env — set a strong DEVICE_SECRET
npm install
npm start          # production
npm run dev        # development (auto-restart on file change)
```

The relay will print its URLs on startup:

```
UssdAutomator Relay running on port 3000
  Web UI:          http://localhost:3000/
  Status:          GET  http://localhost:3000/status
  Run USSD:        POST http://localhost:3000/run-ussd
  Device socket:   ws://localhost:3000/device?secret=DEVICE_SECRET&deviceId=default
```

To expose it to the internet during development, use a tunnel such as [Cloudflare Tunnel](https://developers.cloudflare.com/cloudflare-one/connections/connect-networks/get-started/):

```bash
cloudflared tunnel --url http://localhost:3000
```

### 4.2 Docker

Build and run locally:

```bash
cd relay
docker build -t ussd-relay .
docker run --env-file .env -p 3000:3000 ussd-relay
```

Run with inline env vars:

```bash
docker run \
  -e DEVICE_SECRET=aBcDeFgHiJkLmNoPqRsTuVwXyZ123456 \
  -e API_TOKEN=my-api-token \
  -e PORT=3000 \
  -p 3000:3000 \
  ussd-relay
```

The `Dockerfile` uses `node:20-alpine` and only copies `server.js` + `public/`; `node_modules` are installed inside the image.

### 4.3 Deploying to Railway

Railway is recommended for simplicity — free hobby tier, automatic HTTPS, custom domains.

1. Push the `relay/` folder to a GitHub repository (it can be a subfolder; Railway supports monorepos).
2. Go to [railway.app](https://railway.app) → **New Project** → **Deploy from GitHub repo**.
3. Select the repo, set the **Root Directory** to `relay` (or leave blank if it's standalone).
4. Railway auto-detects Node.js and runs `npm start`.
5. Go to **Variables** tab and add:
   - `DEVICE_SECRET` = your secret
   - `API_TOKEN` = your token (optional)
   - `PORT` = `3000` (Railway sets `PORT` automatically; you can omit this)
6. Go to **Settings → Networking** → **Generate Domain** for a free `*.up.railway.app` URL.

Your WebSocket URL will be:

```
wss://your-app.up.railway.app/device?secret=YOUR_SECRET&deviceId=default
```

### 4.4 Deploying to Render

1. Push `relay/` to GitHub.
2. Go to [render.com](https://render.com) → **New** → **Web Service**.
3. Connect your repo. Set:
   - **Root Directory:** `relay`
   - **Build Command:** `npm install`
   - **Start Command:** `node server.js`
   - **Instance Type:** Free
4. Under **Environment**, add `DEVICE_SECRET`, `API_TOKEN` (optional).
5. Render provides a free `*.onrender.com` HTTPS/WSS domain.

> **Note:** Render's free tier spins down after 15 minutes of inactivity. The Android app's auto-reconnect will wake it back up (initial reconnect may take ~30 s).

### 4.5 Deploying to Fly.io

Fly.io provides persistent servers (no spin-down) with a generous free tier.

```bash
cd relay
fly auth login
fly launch          # creates fly.toml, detects Node.js / Docker
fly secrets set DEVICE_SECRET=aBcDeFgHiJkLmNoPqRsTuVwXyZ123456
fly secrets set API_TOKEN=my-api-token   # optional
fly deploy
```

Fly automatically handles TLS. Your WebSocket URL:

```
wss://your-app.fly.dev/device?secret=YOUR_SECRET&deviceId=default
```

---

## 5. Connecting the Android App to the Relay

### In-App Setup (Relay Connection card)

1. Open the **UssdAutomator** app.  
2. In the **Relay Connection** card at the top, enter the full WebSocket URL:

   ```
   wss://your-relay.example.com/device?secret=YOUR_DEVICE_SECRET&deviceId=default
   ```

3. Tap **Connect to Relay**.
4. The status indicator turns green and shows **"Connected to relay"** when the handshake succeeds.

### Reconnection Behaviour

The `RelayClient` automatically reconnects with **exponential backoff**:

| Attempt | Delay |
|---|---|
| 1 | 3 s |
| 2 | 6 s |
| 3 | 12 s |
| … | doubles each time |
| max | 60 s |

Reconnection stops only when:
- The user taps **Disconnect** in the app.
- The relay rejects the connection with code **`4001` (Unauthorized)** — meaning the `DEVICE_SECRET` is wrong.

### Multiple Devices

Connect a second phone by using a different `deviceId`:

```
wss://your-relay.example.com/device?secret=YOUR_DEVICE_SECRET&deviceId=phone2
```

Callers then target it explicitly:

```json
{ "ussdCode": "*123#", "deviceId": "phone2" }
```

---

## 6. Web UIs

### 6.1 Device Web UI (served by the Android app)

Accessible at `http://<device-IP>:<port>/` when the HTTP server is running.

**Features:**
- **Settings bar** — save the API token to `localStorage` once; it is sent automatically with every request.
- **Task Builder** — compose USSD tasks: code, ordered sequence steps (add/remove), repeat count, SIM slot, optional error callback URL.
- **Saved Tasks** — saved to `localStorage`; click **Run** to execute or **Delete** to remove.
- **Results panel** — shows each USSD response per run and step; failures highlighted in red.

### 6.2 Relay Web UI (served by the relay server)

Accessible at `https://<relay-host>/`.

**Features:**
- Same Task Builder and Saved Tasks interface as the device UI.
- **Device ID field** — target a specific connected device.
- **Device Status panel** — polls `GET /status` every 15 seconds; lists all connected devices with a green/grey indicator.

---

## 7. React Native Bridge API

### ussd.ts

```typescript
import {
  sendUssd,            // single USSD call
  runUssdSequence,     // multi-step sequence
  startServer,         // start embedded HTTP server
  stopServer,          // stop embedded HTTP server
  isServerRunning,     // check server state
  subscribeToUssdErrors,  // subscribe to native error events
} from './src/ussd';
```

#### `runUssdSequence(code, sequence, repeatCount, simSlot, onStep, onError)`

| Param | Type | Description |
|---|---|---|
| `code` | `string` | USSD code |
| `sequence` | `string[]` | Follow-up inputs |
| `repeatCount` | `number` | Number of repetitions |
| `simSlot` | `number` | `-1` = default |
| `onStep` | `(run, step, response) => void` | Called for each successful step |
| `onError` | `(event: UssdErrorEvent) => void` | Called on first failure |

#### `startServer(port, apiToken): Promise<ServerInfo>`

Returns `{ url: string }` with the base URL of the running server.

#### `subscribeToUssdErrors(handler): () => void`

Returns an unsubscribe function. The `handler` receives `UssdErrorEvent`:

```typescript
interface UssdErrorEvent {
  ussdCode:    string;
  error:       string;
  failedAtRun:  number;
  failedAtStep: number;
  timestamp:   number;
}
```

---

### relay.ts

```typescript
import {
  connectRelay,           // open WebSocket to relay
  disconnectRelay,        // close WebSocket
  isRelayConnected,       // check current state
  subscribeToRelayStatus, // subscribe to status events
} from './src/relay';
```

#### `connectRelay(relayWsUrl: string): Promise<void>`

Opens the WebSocket. Status updates arrive asynchronously via `RelayStatus` events.

#### `subscribeToRelayStatus(handler): () => void`

```typescript
interface RelayStatusEvent {
  connected: boolean;
  message:   string;  // e.g. "Connected to relay", "Disconnected — …"
}
```

---

## 8. USSD Execution Internals

### Execution model (`UssdExecutor`)

- All work runs on a **background thread** (the main thread is used only to post the `TelephonyManager.sendUssdRequest` call, which Android requires).
- A `CountDownLatch` synchronises the async carrier callback back to the caller thread.
- Each step waits up to **30 seconds** for a carrier response; times out with `success: false`.
- Between steps in the same run: **800 ms** delay.
- Between consecutive runs: **1 500 ms** delay.
- `repeatCount` is clamped to **100** on the relay, and accepted as-is by the local HTTP server (also enforced at 100 by the server).

### Fail-fast

The sequence **stops at the first failed step**. `SequenceResult.failedAtRun` and `failedAtStep` record where execution halted:

| `failedAtStep` | Meaning |
|---|---|
| `0` | The initial USSD dial failed (before any sequence steps) |
| `1` | The first follow-up input (`sequence[0]`) failed |
| `n` | `sequence[n-1]` failed |

---

## 9. Permissions Reference

All permissions are declared in `AndroidManifest.xml`:

| Permission | Why |
|---|---|
| `INTERNET` | Relay WebSocket connection + webhook delivery |
| `CALL_PHONE` | Required by `TelephonyManager.sendUssdRequest` |
| `READ_PHONE_STATE` | Required by `TelephonyManager.sendUssdRequest` on API 26+ |
| `READ_PHONE_NUMBERS` | Required for dual-SIM subscription enumeration |
| `ACCESS_WIFI_STATE` | Used to read the device's local IP for the URL display |

`CALL_PHONE` and `READ_PHONE_STATE` are **runtime permissions** (dangerous) — the user must grant them when prompted.

---

## 10. Security Considerations

| Area | Recommendation |
|---|---|
| `DEVICE_SECRET` | Use a random string of ≥ 32 characters. Treat it like a password — never commit it to source control. Use environment variables or a secrets manager. |
| `API_TOKEN` | Set a strong token for any internet-facing relay. Anyone with the token can trigger USSD calls on the device. |
| Local HTTP server | The NanoHTTPD server binds on all interfaces; anyone on the same Wi-Fi can reach it. Use `API_TOKEN` on shared networks. |
| TLS | Always use `wss://` and `https://` for the relay in production. The relay does not handle TLS itself — terminate TLS at a reverse proxy, or use a platform that provides it (Railway/Render/Fly all do this automatically). |
| `repeatCount` | Clamped to 100 to prevent accidental or malicious USSD flooding. |
| Webhook URLs | The device and relay send webhooks to caller-supplied URLs with no SSRF filtering. Deploy only in trusted environments or add an allowlist. |

---

## 11. Troubleshooting

### "No device connected" from relay

- Ensure the app is open and the **Relay Connection** card shows a green indicator.
- Check that the `DEVICE_SECRET` in the app URL matches the relay's `DEVICE_SECRET` env var exactly.
- If using Render free tier, the relay may have spun down — wait ~30 s and retry.

### USSD request fails with code `-1`

Common causes on Android:
- Another USSD dialog is already open (dismiss it and retry).
- The carrier rejected the USSD code — verify it works when dialled manually.
- `CALL_PHONE` permission was not granted — check App Permissions in Android Settings.

### "Android 8.0 (API 26) or higher is required"

`TelephonyManager.sendUssdRequest` was added in API 26. The minimum SDK is already set to 26 in `build.gradle`. If you see this message, the APK is running on an older device.

### Relay WebSocket closes with code `4001`

The `DEVICE_SECRET` in the app does not match the server. Edit the relay URL in the app to use the correct secret.

### App shows "Reconnecting…" in a loop

- Relay server is not reachable (wrong hostname, firewall, etc.).
- `DEVICE_SECRET` is correct but the relay is still starting up — wait a moment.
- The relay process crashed — check server logs.

### Webhook not received

- Verify the `callbackUrl` is publicly reachable from the device (direct endpoint) or from the relay server (relay endpoint).
- Webhook delivery is fire-and-forget with a 10 s timeout; errors are silently discarded.
- Check your webhook receiver for `POST` requests with `Content-Type: application/json`.

### SIM slot ignored

- Dual-SIM slot selection requires the `READ_PHONE_NUMBERS` permission to be granted.
- On some devices `simSlot: 1` maps to the second physical tray; try `0` and `1` to determine which is which.
- Some carriers only allow USSD on the primary SIM regardless of slot selection.
