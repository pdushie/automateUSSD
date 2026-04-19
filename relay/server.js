'use strict';

const express = require('express');
const { WebSocketServer, WebSocket } = require('ws');
const { createServer } = require('http');
const crypto = require('crypto');
const path = require('path');

// ── Config ────────────────────────────────────────────────────────────────────

const DEVICE_SECRET = process.env.DEVICE_SECRET;
const API_TOKEN     = process.env.API_TOKEN || '';
const PORT          = parseInt(process.env.PORT || '3000', 10);

if (!DEVICE_SECRET) {
  console.error('FATAL: DEVICE_SECRET environment variable is required.');
  process.exit(1);
}

// ── App setup ─────────────────────────────────────────────────────────────────

const app    = express();
const server = createServer(app);

app.use(express.json());
app.use(express.static(path.join(__dirname, 'public')));

// ── State ─────────────────────────────────────────────────────────────────────

/** deviceId → WebSocket */
const devices = new Map();

/** requestId → { resolve, reject, timer, deviceId } */
const pending = new Map();

// ── WebSocket server (device connections) ─────────────────────────────────────

const wss = new WebSocketServer({ server, path: '/device' });

wss.on('connection', (ws, req) => {
  const url      = new URL(req.url, 'ws://localhost');
  const secret   = url.searchParams.get('secret');
  const deviceId = url.searchParams.get('deviceId') || 'default';

  if (secret !== DEVICE_SECRET) {
    ws.close(4001, 'Unauthorized');
    return;
  }

  // Replace any existing connection for this deviceId
  const existing = devices.get(deviceId);
  if (existing && existing.readyState === WebSocket.OPEN) {
    existing.close(1001, 'Replaced by new connection');
  }

  devices.set(deviceId, ws);
  console.log(`[${deviceId}] Device connected from ${req.socket.remoteAddress}`);

  ws.on('message', (data) => {
    let msg;
    try { msg = JSON.parse(data.toString()); } catch { return; }

    switch (msg.type) {
      case 'ussd_response': {
        const pend = pending.get(msg.requestId);
        if (pend) {
          clearTimeout(pend.timer);
          pending.delete(msg.requestId);
          pend.resolve(msg);
        }
        break;
      }
      case 'ping':
        ws.send(JSON.stringify({ type: 'pong' }));
        break;
    }
  });

  ws.on('close', (code) => {
    if (devices.get(deviceId) === ws) devices.delete(deviceId);
    console.log(`[${deviceId}] Device disconnected (code ${code})`);

    // Reject all pending requests tied to this device
    for (const [id, pend] of pending) {
      if (pend.deviceId === deviceId) {
        clearTimeout(pend.timer);
        pend.reject(new Error('Device disconnected while request was in flight.'));
        pending.delete(id);
      }
    }
  });

  ws.on('error', (err) => {
    console.error(`[${deviceId}] WebSocket error: ${err.message}`);
  });
});

// ── Auth middleware ───────────────────────────────────────────────────────────

function apiAuth(req, res, next) {
  if (!API_TOKEN) return next();
  const token = req.headers['x-api-token'] || '';
  if (token !== API_TOKEN) {
    return res.status(401).json({ success: false, error: 'Invalid or missing X-Api-Token header.' });
  }
  next();
}

// ── HTTP routes ───────────────────────────────────────────────────────────────

app.get('/status', apiAuth, (_req, res) => {
  const deviceList = [...devices.entries()].map(([id, ws]) => ({
    deviceId: id,
    connected: ws.readyState === WebSocket.OPEN,
  }));
  res.json({ status: 'ok', service: 'UssdAutomator Relay', devices: deviceList });
});

app.post('/run-ussd', apiAuth, (req, res) => {
  const {
    ussdCode,
    sequence    = [],
    repeatCount = 1,
    simSlot     = -1,
    deviceId    = 'default',
    callbackUrl,
  } = req.body;

  if (!ussdCode) {
    return res.status(400).json({ success: false, error: 'Missing required field: ussdCode' });
  }

  const device = devices.get(deviceId);
  if (!device || device.readyState !== WebSocket.OPEN) {
    return res.status(503).json({
      success: false,
      error: `No device connected${deviceId !== 'default' ? ` with id "${deviceId}"` : ''}. Ensure the app is running and connected to the relay.`,
    });
  }

  const requestId = crypto.randomUUID();

  const promise = new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      pending.delete(requestId);
      reject(new Error('Request timed out (120 s). The USSD sequence may still be running on the device.'));
    }, 120_000);
    pending.set(requestId, { resolve, reject, timer, deviceId });
  });

  device.send(JSON.stringify({
    type: 'ussd_request',
    requestId,
    ussdCode,
    sequence,
    repeatCount: Math.max(1, Math.min(100, Number(repeatCount) || 1)),
    simSlot: Number(simSlot) ?? -1,
  }));

  promise
    .then((result) => {
      // Forward error webhook from relay if callbackUrl is set and result failed
      if (callbackUrl && !result.success) {
        sendWebhook(callbackUrl, { ...result, event: 'ussd_error' }).catch(() => {});
      }
      res.json(result);
    })
    .catch((err) => {
      const errBody = { success: false, error: err.message };
      if (callbackUrl) {
        sendWebhook(callbackUrl, { ...errBody, event: 'ussd_error', requestId }).catch(() => {});
      }
      res.status(504).json(errBody);
    });
});

// ── Webhook helper ────────────────────────────────────────────────────────────

async function sendWebhook(url, payload) {
  const { default: fetch } = await import('node-fetch').catch(() => ({ default: globalThis.fetch }));
  const fn = fetch || globalThis.fetch;
  await fn(url, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'User-Agent': 'UssdAutomator-Relay/1.0' },
    body: JSON.stringify(payload),
    signal: AbortSignal.timeout(10_000),
  });
}

// ── Start ─────────────────────────────────────────────────────────────────────

server.listen(PORT, () => {
  console.log(`\nUssdAutomator Relay running on port ${PORT}`);
  console.log(`  Web UI:          http://localhost:${PORT}/`);
  console.log(`  Status:          GET  http://localhost:${PORT}/status`);
  console.log(`  Run USSD:        POST http://localhost:${PORT}/run-ussd`);
  console.log(`  Device socket:   ws://localhost:${PORT}/device?secret=DEVICE_SECRET&deviceId=default\n`);
});

// ── Graceful shutdown ─────────────────────────────────────────────────────────

process.on('SIGTERM', () => {
  console.log('Shutting down relay...');
  devices.forEach((ws) => ws.close(1001, 'Server shutting down'));
  for (const [, pend] of pending) {
    clearTimeout(pend.timer);
    pend.reject(new Error('Server shutting down'));
  }
  server.close(() => process.exit(0));
});
