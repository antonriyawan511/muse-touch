// Tes lokal worker.js v2 (envelope opak E2E) — tanpa akun Cloudflare.
// Jalankan: node --test
import { test } from "node:test";
import assert from "node:assert/strict";
import worker, {
  isValidDeviceId,
  clampTimeoutMs,
  timingSafeEqualStr,
  bearerToken,
  encodeBinaryFrame,
  decodeBinaryFrame,
  parseEncEnvelope,
  RelayRoom,
} from "../worker.js";

const UUID = "123e4567-e89b-12d3-a456-426614174000";
const PAYLOAD_B64 = Buffer.from(new Uint8Array(40).fill(7)).toString("base64");

test("isValidDeviceId", () => {
  assert.equal(isValidDeviceId("redmi9"), true);
  assert.equal(isValidDeviceId("hp_01"), true);
  assert.equal(isValidDeviceId(""), false);
  assert.equal(isValidDeviceId("ada spasi"), false);
  assert.equal(isValidDeviceId("../etc"), false);
  assert.equal(isValidDeviceId("x".repeat(65)), false);
  assert.equal(isValidDeviceId(null), false);
});

test("clampTimeoutMs", () => {
  assert.equal(clampTimeoutMs(undefined), 25_000);
  assert.equal(clampTimeoutMs("bukan angka"), 25_000);
  assert.equal(clampTimeoutMs(10), 1_000);
  assert.equal(clampTimeoutMs(999_999), 55_000);
  assert.equal(clampTimeoutMs(12_345), 12_345);
});

test("timingSafeEqualStr", async () => {
  assert.equal(await timingSafeEqualStr("token-rahasia-123", "token-rahasia-123"), true);
  assert.equal(await timingSafeEqualStr("token-rahasia-123", "token-rahasia-124"), false);
  assert.equal(await timingSafeEqualStr("pendek", "jauh-lebih-panjang-sekali"), false);
  assert.equal(await timingSafeEqualStr("", ""), false);
  assert.equal(await timingSafeEqualStr(null, "x"), false);
});

test("bearerToken", () => {
  const req = (v) => ({ headers: new Headers(v ? { Authorization: v } : {}) });
  assert.equal(bearerToken(req("Bearer abc123")), "abc123");
  assert.equal(bearerToken(req("bearer  abc123 ")), "abc123");
  assert.equal(bearerToken(req("Basic abc123")), null);
  assert.equal(bearerToken(req(null)), null);
});

test("parseEncEnvelope menerima envelope opak valid", () => {
  assert.deepEqual(
    parseEncEnvelope({ type: "enc", id: UUID, payload: PAYLOAD_B64, timeout_ms: 5_000 }),
    { id: UUID, payload: PAYLOAD_B64, timeoutMs: 5_000 }
  );
  assert.equal(
    parseEncEnvelope({ type: "enc", id: UUID, payload: PAYLOAD_B64 }).timeoutMs,
    25_000
  );
});

test("parseEncEnvelope menolak plaintext lama & envelope rusak", () => {
  assert.equal(parseEncEnvelope({ action: "state" }), null); // plaintext lama
  assert.equal(parseEncEnvelope({ cmd: { action: "tap", x: 1 } }), null);
  assert.equal(parseEncEnvelope({ type: "cmd", id: UUID, payload: PAYLOAD_B64 }), null);
  assert.equal(parseEncEnvelope({ type: "enc", payload: PAYLOAD_B64 }), null); // tanpa id
  assert.equal(parseEncEnvelope({ type: "enc", id: "bukan-uuid", payload: PAYLOAD_B64 }), null);
  assert.equal(parseEncEnvelope({ type: "enc", id: UUID }), null); // tanpa payload
  assert.equal(parseEncEnvelope({ type: "enc", id: UUID, payload: "!!!" }), null);
  assert.equal(parseEncEnvelope({ type: "enc", id: UUID, payload: "AAAA" }), null); // < nonce
  // Field perintah plaintext ikut dalam envelope -> tolak.
  assert.equal(
    parseEncEnvelope({ type: "enc", id: UUID, payload: PAYLOAD_B64, action: "state" }),
    null
  );
  assert.equal(parseEncEnvelope(null), null);
  assert.equal(parseEncEnvelope([1, 2]), null);
});

test("encode/decode frame biner enc_result", () => {
  const payload = new Uint8Array([9, 8, 7, 6, 5]); // nonce+ciphertext opak
  const frame = encodeBinaryFrame({ type: "enc_result", id: UUID }, payload);
  const decoded = decodeBinaryFrame(frame);
  assert.equal(decoded.header.type, "enc_result");
  assert.equal(decoded.header.id, UUID);
  assert.deepEqual([...decoded.payload], [...payload]);
});

test("decodeBinaryFrame menolak frame rusak", () => {
  assert.equal(decodeBinaryFrame(new Uint8Array([])), null);
  assert.equal(decodeBinaryFrame(new Uint8Array([0, 0, 0, 5, 123])), null);
  assert.equal(decodeBinaryFrame("bukan bytes"), null);
});

// ------------------------------------------------------------- RelayRoom

function makeRoom(sockets) {
  const ctx = {
    getWebSockets: () => sockets,
    acceptWebSocket: () => {},
    setWebSocketAutoResponse: () => {},
  };
  return new RelayRoom(ctx, {});
}

function cmdRequest(body) {
  return new Request("https://relay.internal/cmd", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  });
}

test("RelayRoom: envelope diteruskan persis, hasil opak dikembalikan biner", async () => {
  const sent = [];
  const socket = { send: (m) => sent.push(m), close: () => {} };
  const room = makeRoom([socket]);
  const opaque = new Uint8Array(48).fill(3); // nonce+ciphertext hasil
  const pending = room.fetch(
    cmdRequest({ id: UUID, payload: PAYLOAD_B64, timeout_ms: 5_000 })
  );
  await new Promise((r) => setImmediate(r));
  // Frame ke HP: envelope persis, tanpa timeout_ms.
  assert.deepEqual(JSON.parse(sent[0]), { type: "enc", id: UUID, payload: PAYLOAD_B64 });
  const frame = encodeBinaryFrame({ type: "enc_result", id: UUID }, opaque);
  await room.webSocketMessage(socket, frame.buffer);
  const res = await pending;
  assert.equal(res.status, 200);
  assert.equal(res.headers.get("Content-Type"), "application/octet-stream");
  assert.equal(res.headers.get("X-Relay-Id"), UUID);
  assert.ok(res.headers.get("X-Relay-Rtt-Ms") !== null);
  assert.deepEqual([...new Uint8Array(await res.arrayBuffer())], [...opaque]);
});

test("RelayRoom: HP offline -> 503", async () => {
  const room = makeRoom([]);
  const res = await room.fetch(
    cmdRequest({ id: UUID, payload: PAYLOAD_B64, timeout_ms: 5_000 })
  );
  assert.equal(res.status, 503);
});

test("RelayRoom: timeout -> 504, putus -> 502", async () => {
  const socket = { send: () => {}, close: () => {} };
  const room = makeRoom([socket]);
  const resTimeout = await room.fetch(
    cmdRequest({ id: UUID, payload: PAYLOAD_B64, timeout_ms: 20 })
  );
  assert.equal(resTimeout.status, 504);

  const pending = room.fetch(
    cmdRequest({ id: UUID, payload: PAYLOAD_B64, timeout_ms: 5_000 })
  );
  await new Promise((r) => setImmediate(r));
  await room.webSocketClose(socket, 1006, "", false);
  assert.equal((await pending).status, 502);
});

test("RelayRoom: hasil teks plaintext lama diabaikan, ping dijawab pong", async () => {
  const sent = [];
  const socket = { send: (m) => sent.push(m), close: () => {} };
  const room = makeRoom([socket]);
  await room.webSocketMessage(socket, '{"type":"ping"}');
  assert.deepEqual(sent, ['{"type":"pong"}']);
  // Frame hasil lama tidak menyelesaikan apa pun (tidak melempar).
  await room.webSocketMessage(
    socket,
    JSON.stringify({ type: "result", id: UUID, ok: true, result: {} })
  );
});

// ------------------------------------------------------------- Worker fetch

function makeEnv(room) {
  return {
    RELAY_CLIENT_TOKEN: "client-token-test",
    RELAY_DEVICE_TOKEN: "device-token-test",
    RELAY_ROOM: {
      idFromName: (n) => n,
      get: () => ({ fetch: (url, init) => room.fetch(new Request(url, init)) }),
    },
  };
}

test("Worker: health publik version 2, health device butuh token klien", async () => {
  const env = makeEnv(makeRoom([]));
  const pub = await worker.fetch(new Request("https://r/health"), env);
  assert.equal(pub.status, 200);
  assert.deepEqual(await pub.json(), { ok: true, app: "muse-touch-relay", version: 2 });

  const noToken = await worker.fetch(new Request("https://r/health?device=redmi9"), env);
  assert.equal(noToken.status, 401);

  const ok = await worker.fetch(
    new Request("https://r/health?device=redmi9", {
      headers: { Authorization: "Bearer client-token-test" },
    }),
    env
  );
  assert.equal(ok.status, 200);
  assert.deepEqual(await ok.json(), { ok: true, device_connected: false });
});

test("Worker: /cmd tanpa token 401, plaintext lama 400, envelope opak offline 503", async () => {
  const env = makeEnv(makeRoom([]));
  const post = (body, token) =>
    worker.fetch(
      new Request("https://r/cmd?device=redmi9", {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          ...(token ? { Authorization: `Bearer ${token}` } : {}),
        },
        body: JSON.stringify(body),
      }),
      env
    );
  const envelope = { type: "enc", id: UUID, payload: PAYLOAD_B64, timeout_ms: 25_000 };
  assert.equal((await post(envelope, null)).status, 401);
  assert.equal((await post({ action: "state" }, "client-token-test")).status, 400);
  assert.equal(
    (await post({ cmd: { action: "state" } }, "client-token-test")).status,
    400
  );
  assert.equal((await post(envelope, "client-token-test")).status, 503);
});
