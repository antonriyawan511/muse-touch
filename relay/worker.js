// Muse Touch Relay v2 — Cloudflare Worker + Durable Object
// Envelope OPAK terenkripsi ujung-ke-ujung (E2E): relay TIDAK melihat
// plaintext perintah maupun hasil. Kunci enkripsi hanya ada di Muse
// (klien) dan HP; relay hanya meneruskan ciphertext.
//
// Arsitektur:
//   HP (Muse Touch) --WebSocket keluar--> Worker/DO <--HTTPS POST-- Muse
// Satu Durable Object per perangkat ("ruangan"), satu koneksi HP aktif.
//
// Endpoint:
//   GET  /health                  -> publik {ok:true,app:"muse-touch-relay",version:2}
//   GET  /health?device=<id>      -> token klien; {ok, device_connected}
//   GET  /ws?device=<id>          -> upgrade WebSocket, khusus HP (token perangkat)
//   POST /cmd?device=<id>         -> khusus klien (token klien), body envelope opak
//
// Autentikasi: header "Authorization: Bearer <token>".
//   RELAY_DEVICE_TOKEN : token HP     (secret Worker)
//   RELAY_CLIENT_TOKEN : token klien  (secret Worker)
//
// Protokol envelope opak:
//   Klien -> Worker (POST /cmd, JSON):
//     {"type":"enc","id":"<uuid>","payload":"<base64 nonce+ciphertext>",
//      "timeout_ms":25000}
//     Body plaintext lama (tanpa type:"enc"/payload, atau berisi field
//     perintah seperti action/cmd) ditolak 400.
//   Worker -> HP (frame teks JSON, envelope persis tanpa timeout_ms):
//     {"type":"enc","id":"<uuid>","payload":"<base64 nonce+ciphertext>"}
//   HP -> Worker (frame BINER):
//     [4 byte BE: panjang header][header JSON {"type":"enc_result","id":"<uuid>"}]
//     [payload opak biner nonce+ciphertext]
//   Worker -> Klien: payload opak apa adanya sebagai body biner
//     application/octet-stream + header X-Relay-Id, X-Relay-Rtt-Ms.
//   Heartbeat: HP mengirim teks persis {"type":"ping"}; dijawab otomatis
//     {"type":"pong"} oleh runtime (auto-response) tanpa membangunkan DO.
//
// Status: 401 token salah/tidak ada, 400 envelope tidak valid,
//   413 body >128 KiB, 503 HP offline, 504 timeout, 502 HP putus/gagal kirim.
// Batas: body POST /cmd 128 KiB, pesan WebSocket HP 1 MiB.

const MAX_CMD_BYTES = 128 * 1024;
const MAX_WS_BYTES = 1024 * 1024;
const DEFAULT_TIMEOUT_MS = 25_000;
const MIN_TIMEOUT_MS = 1_000;
const MAX_TIMEOUT_MS = 55_000;
const UUID_RE = /^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$/;
const BASE64_RE = /^[A-Za-z0-9+/=_-]+$/;

// ---------------------------------------------------------------- util murni

/** ID perangkat: huruf/angka/-/_ , 1-64 karakter. */
export function isValidDeviceId(id) {
  return typeof id === "string" && /^[A-Za-z0-9_-]{1,64}$/.test(id);
}

/** Batasi timeout perintah ke rentang yang wajar. */
export function clampTimeoutMs(value) {
  const n = Number(value);
  if (!Number.isFinite(n)) return DEFAULT_TIMEOUT_MS;
  return Math.min(MAX_TIMEOUT_MS, Math.max(MIN_TIMEOUT_MS, Math.round(n)));
}

/**
 * Perbandingan string konstan-waktu: kedua nilai di-hash SHA-256 dulu
 * (panjang tetap 32 byte) lalu dibandingkan byte demi byte tanpa
 * early-exit, sehingga waktu tidak membocorkan posisi perbedaan.
 */
export async function timingSafeEqualStr(a, b) {
  if (typeof a !== "string" || typeof b !== "string" || a.length === 0 || b.length === 0) {
    return false;
  }
  const enc = new TextEncoder();
  const [ha, hb] = await Promise.all([
    crypto.subtle.digest("SHA-256", enc.encode(a)),
    crypto.subtle.digest("SHA-256", enc.encode(b)),
  ]);
  const va = new Uint8Array(ha);
  const vb = new Uint8Array(hb);
  let diff = 0;
  for (let i = 0; i < va.length; i++) diff |= va[i] ^ vb[i];
  return diff === 0;
}

/** Ambil token dari header Authorization: Bearer <token>. */
export function bearerToken(request) {
  const h = request.headers.get("Authorization") || "";
  const m = /^Bearer\s+(.+)$/i.exec(h.trim());
  return m ? m[1].trim() : null;
}

/** Encode frame biner: [4B BE panjang header][header JSON][payload opak]. */
export function encodeBinaryFrame(header, payload) {
  const headerBytes = new TextEncoder().encode(JSON.stringify(header));
  const out = new Uint8Array(4 + headerBytes.length + payload.length);
  new DataView(out.buffer).setUint32(0, headerBytes.length, false);
  out.set(headerBytes, 4);
  out.set(payload, 4 + headerBytes.length);
  return out;
}

/** Decode frame biner. Mengembalikan {header, payload} atau null. */
export function decodeBinaryFrame(bytes) {
  if (!(bytes instanceof Uint8Array) || bytes.length < 4) return null;
  const headerLen = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength)
    .getUint32(0, false);
  if (headerLen === 0 || headerLen > 16 * 1024 || 4 + headerLen > bytes.length) return null;
  let header;
  try {
    header = JSON.parse(new TextDecoder().decode(bytes.subarray(4, 4 + headerLen)));
  } catch {
    return null;
  }
  return { header, payload: bytes.subarray(4 + headerLen) };
}

/**
 * Validasi envelope opak POST /cmd.
 * Hanya menerima {"type":"enc","id":"<uuid>","payload":"<base64>",...}.
 * Body plaintext lama / field perintah apa pun -> null (ditolak 400).
 */
export function parseEncEnvelope(body) {
  if (!body || typeof body !== "object" || Array.isArray(body)) return null;
  if (body.type !== "enc") return null;
  if (typeof body.id !== "string" || !UUID_RE.test(body.id)) return null;
  if (
    typeof body.payload !== "string" ||
    body.payload.length < 16 || // minimal nonce (12B) dalam base64
    !BASE64_RE.test(body.payload)
  ) {
    return null;
  }
  // Tolak field di luar envelope agar plaintext tidak ikut terkirim.
  for (const k of Object.keys(body)) {
    if (!["type", "id", "payload", "timeout_ms"].includes(k)) return null;
  }
  return { id: body.id, payload: body.payload, timeoutMs: clampTimeoutMs(body.timeout_ms) };
}

// ------------------------------------------------------------------- respons

function jsonResponse(obj, status = 200, extraHeaders = {}) {
  return new Response(JSON.stringify(obj), {
    status,
    headers: { "Content-Type": "application/json; charset=utf-8", ...extraHeaders },
  });
}

function errorResponse(status, message) {
  return jsonResponse({ ok: false, error: message }, status);
}

// -------------------------------------------------------------------- Worker

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const device = url.searchParams.get("device");

    if (url.pathname === "/health" && request.method === "GET") {
      if (!device) {
        return jsonResponse({ ok: true, app: "muse-touch-relay", version: 2 });
      }
      // Status perangkat hanya untuk pemegang token klien.
      if (!(await timingSafeEqualStr(bearerToken(request), env.RELAY_CLIENT_TOKEN))) {
        return errorResponse(401, "token tidak valid");
      }
      if (!isValidDeviceId(device)) return errorResponse(400, "device tidak valid");
      const stub = env.RELAY_ROOM.get(env.RELAY_ROOM.idFromName(device));
      return stub.fetch("https://relay.internal/status");
    }

    if (url.pathname === "/ws" && request.method === "GET") {
      if (!isValidDeviceId(device)) return errorResponse(400, "device tidak valid");
      if (!(await timingSafeEqualStr(bearerToken(request), env.RELAY_DEVICE_TOKEN))) {
        return errorResponse(401, "token tidak valid");
      }
      if ((request.headers.get("Upgrade") || "").toLowerCase() !== "websocket") {
        return errorResponse(426, "perlu upgrade WebSocket");
      }
      const stub = env.RELAY_ROOM.get(env.RELAY_ROOM.idFromName(device));
      return stub.fetch("https://relay.internal/ws", request);
    }

    if (url.pathname === "/cmd" && request.method === "POST") {
      if (!isValidDeviceId(device)) return errorResponse(400, "device tidak valid");
      if (!(await timingSafeEqualStr(bearerToken(request), env.RELAY_CLIENT_TOKEN))) {
        return errorResponse(401, "token tidak valid");
      }
      const declared = Number(request.headers.get("Content-Length") || 0);
      if (declared > MAX_CMD_BYTES) return errorResponse(413, "body terlalu besar");
      const text = await request.text();
      if (new TextEncoder().encode(text).length > MAX_CMD_BYTES) {
        return errorResponse(413, "body terlalu besar");
      }
      let body;
      try {
        body = JSON.parse(text);
      } catch {
        return errorResponse(400, "body bukan JSON valid");
      }
      const envlp = parseEncEnvelope(body);
      if (!envlp) {
        return errorResponse(400, "body harus envelope opak {type:enc,id,payload}");
      }
      const stub = env.RELAY_ROOM.get(env.RELAY_ROOM.idFromName(device));
      return stub.fetch("https://relay.internal/cmd", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          id: envlp.id,
          payload: envlp.payload,
          timeout_ms: envlp.timeoutMs,
        }),
      });
    }

    return errorResponse(404, "endpoint tidak dikenal");
  },
};

// ------------------------------------------------------------- Durable Object

export class RelayRoom {
  constructor(ctx, env) {
    this.ctx = ctx;
    this.env = env;
    // id envelope -> {resolve, timer}
    this.pending = new Map();
    // Heartbeat dijawab runtime tanpa membangunkan DO (hemat biaya/baterai).
    try {
      this.ctx.setWebSocketAutoResponse(
        new WebSocketRequestResponsePair('{"type":"ping"}', '{"type":"pong"}')
      );
    } catch {
      // Runtime lama tanpa auto-response: ping ditangani di webSocketMessage.
    }
  }

  deviceSocket() {
    const sockets = this.ctx.getWebSockets();
    return sockets.length > 0 ? sockets[0] : null;
  }

  async fetch(request) {
    const url = new URL(request.url);

    if (url.pathname === "/status") {
      return jsonResponse({ ok: true, device_connected: this.deviceSocket() !== null });
    }

    if (url.pathname === "/ws") {
      // Satu koneksi HP aktif: koneksi baru menggantikan yang lama.
      for (const old of this.ctx.getWebSockets()) {
        try {
          old.close(4001, "digantikan koneksi baru");
        } catch {
          /* abaikan */
        }
      }
      const pair = new WebSocketPair();
      const [client, server] = Object.values(pair);
      this.ctx.acceptWebSocket(server); // API hibernasi
      return new Response(null, { status: 101, webSocket: client });
    }

    if (url.pathname === "/cmd" && request.method === "POST") {
      const { id, payload, timeout_ms } = await request.json();
      const socket = this.deviceSocket();
      if (!socket) return errorResponse(503, "perangkat tidak terhubung ke relay");
      if (this.pending.has(id)) return errorResponse(409, "id envelope duplikat");

      const startedAt = Date.now();
      const resultPromise = new Promise((resolve) => {
        const timer = setTimeout(() => {
          this.pending.delete(id);
          resolve({ kind: "timeout" });
        }, timeout_ms);
        this.pending.set(id, { resolve, timer });
      });

      try {
        // Envelope persis seperti dari klien, tanpa timeout_ms.
        socket.send(JSON.stringify({ type: "enc", id, payload }));
      } catch {
        const entry = this.pending.get(id);
        if (entry) {
          clearTimeout(entry.timer);
          this.pending.delete(id);
        }
        return errorResponse(502, "gagal mengirim envelope ke perangkat");
      }

      const outcome = await resultPromise;
      const rttMs = Date.now() - startedAt;
      const relayHeaders = { "X-Relay-Id": id, "X-Relay-Rtt-Ms": String(rttMs) };
      if (outcome.kind === "timeout") {
        return jsonResponse(
          { ok: false, error: "timeout menunggu respons perangkat", relay_id: id },
          504,
          relayHeaders
        );
      }
      if (outcome.kind === "disconnected") {
        return jsonResponse(
          { ok: false, error: "perangkat terputus saat perintah berjalan", relay_id: id },
          502,
          relayHeaders
        );
      }
      // Payload opak (nonce+ciphertext) apa adanya; relay tidak membacanya.
      return new Response(outcome.payload, {
        status: 200,
        headers: { "Content-Type": "application/octet-stream", ...relayHeaders },
      });
    }

    return errorResponse(404, "endpoint internal tidak dikenal");
  }

  settle(id, outcome) {
    const entry = this.pending.get(id);
    if (!entry) return; // respons terlambat/duplikat: abaikan
    clearTimeout(entry.timer);
    this.pending.delete(id);
    entry.resolve(outcome);
  }

  async webSocketMessage(ws, message) {
    if (typeof message === "string") {
      if (message.length > MAX_WS_BYTES) return;
      // Hanya heartbeat teks yang dikenal; hasil plaintext lama diabaikan.
      if (message === '{"type":"ping"}') {
        try {
          ws.send('{"type":"pong"}');
        } catch {
          /* abaikan */
        }
      }
      return;
    }
    // Frame biner: [4B BE panjang header][{"type":"enc_result","id":...}][payload opak]
    const bytes = new Uint8Array(message);
    if (bytes.length > MAX_WS_BYTES) return;
    const decoded = decodeBinaryFrame(bytes);
    if (
      !decoded ||
      decoded.header.type !== "enc_result" ||
      typeof decoded.header.id !== "string"
    ) {
      return;
    }
    this.settle(decoded.header.id, {
      kind: "binary",
      // Salin payload agar tidak menahan buffer frame utuh.
      payload: decoded.payload.slice(),
    });
  }

  async webSocketClose(ws, code, reason, wasClean) {
    this.failAllPending();
  }

  async webSocketError(ws, error) {
    this.failAllPending();
  }

  failAllPending() {
    for (const [id, entry] of this.pending) {
      clearTimeout(entry.timer);
      entry.resolve({ kind: "disconnected" });
      this.pending.delete(id);
    }
  }
}
