#!/usr/bin/env python3
"""Client Muse Touch v1.5: kontrol sentuh Android lewat relay Cloudflare
terenkripsi E2E (AES-256-GCM) dengan fallback Tailscale, atau Tailscale saja.

Contoh:
  # Relay dulu, fallback Tailscale bila relay gagal (perintah idempoten,
  # atau 503 = HP belum terhubung ke relay):
  export MUSE_TOUCH_TOKEN=<token dari aplikasi>
  ./muse_touch.py --relay --host 100.x.x.x --via-proxy state
  ./muse_touch.py --relay tap 500 500 --label "Tap tombol Filter" --step 1
  ./muse_touch.py --relay-only snapshot --screenshot -o layar.webp
  ./muse_touch.py relay-health
  ./muse_touch.py --host 100.x.x.x --via-proxy relay-provision

  # Tailscale saja (perilaku lama):
  ./muse_touch.py --host 100.x.x.x --via-proxy state
  ./muse_touch.py --host 100.x.x.x --via-proxy --session < perintah.jsonl

Konfigurasi relay dibaca dari folder relay/ di samping script ini
(--relay-dir untuk mengganti): .url, .client_token, .pairing_secret,
dan .device_token (hanya untuk relay-provision). Nilai secret tidak
pernah dicetak.

Protokol envelope opak (relay/Worker tidak bisa membaca isi):
  kunci   = HKDF-SHA256(ikm=pairing_secret UTF-8,
                        salt="muse-touch-relay-v1", info="aes-gcm", L=32)
  perintah: plaintext JSON {"ts":<epoch_ms>,"cmd":{...}} dienkripsi
            AES-256-GCM, nonce acak 12B, AAD "<device>|cmd|<id>".
            POST <relay>/cmd?device=<id>, Authorization Bearer client_token,
            body {"type":"enc","id":"<uuid4>",
                  "payload":"<base64(nonce+ciphertext+tag)>",
                  "timeout_ms":N}
  hasil   : body biner opak nonce+ciphertext+tag, AAD "<device>|result|<id>".
            Plaintext: byte pertama '{' -> JSON hasil biasa; selain itu
            [4B BE panjang header][header JSON meta][payload WebP]
            (screenshot lewat action khusus "__screenshot_raw").

Koordinat ternormalisasi 0-1000. Koneksi keep-alive dipakai ulang dalam
satu proses (HTTPS ke relay maupun HTTP via proxy tunnel Tailscale),
jadi --session dan batch jauh lebih cepat daripada request terpisah.
Tanpa dependensi eksternal: AES-GCM lewat ctypes ke libcrypto (OpenSSL),
HKDF dari hmac/hashlib stdlib.

Fallback: perintah idempoten (state, tree, snapshot, health, overlay_*,
screenshot) yang gagal di relay (503/502/504/timeout/koneksi) diulang
lewat Tailscale bila --host diberikan. Perintah non-idempoten (tap,
longpress, swipe, scroll, click_text, set_text, global, batch, ...) yang
statusnya tidak jelas (timeout/502/...) TIDAK diulang; 503 (HP tidak
terhubung, perintah pasti belum jalan) boleh fallback. Hasil ditandai
"_via":"relay"|"tailscale" hanya di output client.
"""
import argparse
import base64
import ctypes
import ctypes.util
import hashlib
import hmac
import http.client
import json
import os
import socket
import ssl
import sys
import time
import uuid
from pathlib import Path
from urllib.parse import quote, urlparse

VERSION = "1.5"
DEFAULT_DEVICE = "redmi9"

IDEMPOTENT_ACTIONS = {
    "state", "tree", "snapshot", "health", "screenshot", "__screenshot_raw",
    "overlay_set", "overlay_step", "overlay_note", "overlay_clear",
    "find_text", "wait_for_text", "sleep", "delay", "wait", "wait_for_package",
}


def is_idempotent(payload):
    return isinstance(payload, dict) and payload.get("action") in IDEMPOTENT_ACTIONS


# --------------------------------------------------------------------------
# Kriptografi: HKDF-SHA256 (stdlib) + AES-256-GCM (ctypes -> libcrypto)
# --------------------------------------------------------------------------

def hkdf_sha256(ikm, salt, info, length=32):
    """HKDF-SHA256 (RFC 5869)."""
    if salt is None:
        salt = b"\x00" * hashlib.sha256().digest_size
    prk = hmac.new(salt, ikm, hashlib.sha256).digest()
    okm = b""
    block = b""
    counter = 1
    while len(okm) < length:
        block = hmac.new(prk, block + info + bytes([counter]),
                         hashlib.sha256).digest()
        okm += block
        counter += 1
    return okm[:length]


def derive_relay_key(pairing_secret):
    return hkdf_sha256(pairing_secret.encode("utf-8"),
                       b"muse-touch-relay-v1", b"aes-gcm", 32)


class CryptoError(Exception):
    pass


_libcrypto = None


def _load_libcrypto():
    global _libcrypto
    if _libcrypto is not None:
        return _libcrypto
    candidates = []
    found = ctypes.util.find_library("crypto")
    if found:
        candidates.append(found)
    candidates += ["libcrypto.so.3", "libcrypto.so", "libeay32.dll",
                   "/opt/homebrew/lib/libcrypto.dylib",
                   "/usr/local/lib/libcrypto.dylib", "libcrypto.dylib"]
    last = None
    for name in candidates:
        try:
            lib = ctypes.CDLL(name)
            break
        except OSError as e:
            last = e
    else:
        raise CryptoError(f"libcrypto (OpenSSL) tidak ditemukan: {last}")
    # argtypes wajib: tanpa itu ctypes memotong pointer 64-bit jadi int.
    vp, cp, ip = ctypes.c_void_p, ctypes.c_char_p, ctypes.POINTER(ctypes.c_int)
    lib.EVP_CIPHER_CTX_new.restype = vp
    lib.EVP_CIPHER_CTX_new.argtypes = []
    lib.EVP_aes_256_gcm.restype = vp
    lib.EVP_aes_256_gcm.argtypes = []
    lib.EVP_CIPHER_CTX_free.argtypes = [vp]
    lib.EVP_CIPHER_CTX_ctrl.argtypes = [vp, ctypes.c_int, ctypes.c_int, vp]
    lib.EVP_CIPHER_CTX_ctrl.restype = ctypes.c_int
    for name in ("EVP_EncryptInit_ex", "EVP_DecryptInit_ex"):
        getattr(lib, name).argtypes = [vp, vp, vp, cp, cp]
        getattr(lib, name).restype = ctypes.c_int
    for name in ("EVP_EncryptUpdate", "EVP_DecryptUpdate"):
        getattr(lib, name).argtypes = [vp, vp, ip, cp, ctypes.c_int]
        getattr(lib, name).restype = ctypes.c_int
    for name in ("EVP_EncryptFinal_ex", "EVP_DecryptFinal_ex"):
        getattr(lib, name).argtypes = [vp, vp, ip]
        getattr(lib, name).restype = ctypes.c_int
    _libcrypto = lib
    return lib


# EVP_CTRL_GCM_* (OpenSSL)
_EVP_CTRL_GCM_SET_IVLEN = 0x9
_EVP_CTRL_GCM_GET_TAG = 0x10
_EVP_CTRL_GCM_SET_TAG = 0x11
_GCM_TAG_LEN = 16
_GCM_NONCE_LEN = 12


def _aes_256_gcm(encrypt, key, nonce, data, aad, tag=None):
    """Satu operasi AES-256-GCM. Enkripsi -> (ciphertext, tag);
    dekripsi -> plaintext (CryptoError bila tag/AAD tidak cocok)."""
    if len(key) != 32:
        raise CryptoError("kunci AES-256 harus 32 byte")
    lib = _load_libcrypto()
    ctx = lib.EVP_CIPHER_CTX_new()
    if not ctx:
        raise CryptoError("EVP_CIPHER_CTX_new gagal")
    try:
        init = lib.EVP_EncryptInit_ex if encrypt else lib.EVP_DecryptInit_ex
        update = lib.EVP_EncryptUpdate if encrypt else lib.EVP_DecryptUpdate
        final = lib.EVP_EncryptFinal_ex if encrypt else lib.EVP_DecryptFinal_ex

        def check(rc, what):
            if rc != 1:
                raise CryptoError(f"{what} gagal (rc={rc})")

        check(init(ctx, lib.EVP_aes_256_gcm(), None, None, None), "Init cipher")
        check(lib.EVP_CIPHER_CTX_ctrl(ctx, _EVP_CTRL_GCM_SET_IVLEN,
                                      len(nonce), None), "set IV length")
        check(init(ctx, None, None, key, nonce), "Init key/IV")
        out_len = ctypes.c_int(0)
        if aad:
            check(update(ctx, None, ctypes.byref(out_len), aad, len(aad)),
                  "AAD")
        out_buf = ctypes.create_string_buffer(len(data) + _GCM_TAG_LEN)
        check(update(ctx, ctypes.addressof(out_buf), ctypes.byref(out_len), data, len(data)),
              "Update")
        total = out_len.value
        if not encrypt:
            if tag is None or len(tag) != _GCM_TAG_LEN:
                raise CryptoError("tag GCM harus 16 byte")
            tag_buf = ctypes.create_string_buffer(tag, _GCM_TAG_LEN)
            check(lib.EVP_CIPHER_CTX_ctrl(ctx, _EVP_CTRL_GCM_SET_TAG,
                                          _GCM_TAG_LEN, ctypes.addressof(tag_buf)), "set tag")
        final_len = ctypes.c_int(0)
        tail = ctypes.create_string_buffer(_GCM_TAG_LEN)
        rc = final(ctx, ctypes.addressof(tail), ctypes.byref(final_len))
        if rc != 1:
            raise CryptoError("verifikasi tag GCM gagal" if not encrypt
                              else f"Final gagal (rc={rc})")
        result = out_buf.raw[:total] + tail.raw[:final_len.value]
        if encrypt:
            tag_buf = ctypes.create_string_buffer(_GCM_TAG_LEN)
            check(lib.EVP_CIPHER_CTX_ctrl(ctx, _EVP_CTRL_GCM_GET_TAG,
                                          _GCM_TAG_LEN, ctypes.addressof(tag_buf)), "get tag")
            return result, tag_buf.raw
        return result
    finally:
        lib.EVP_CIPHER_CTX_free(ctx)


def aes_gcm_encrypt(key, nonce, plaintext, aad=b""):
    """-> nonce + ciphertext + tag (format payload envelope)."""
    ciphertext, tag = _aes_256_gcm(True, key, nonce, plaintext, aad)
    return nonce + ciphertext + tag


def aes_gcm_decrypt(key, blob, aad=b""):
    """blob = nonce(12) + ciphertext + tag(16) -> plaintext."""
    if len(blob) < _GCM_NONCE_LEN + _GCM_TAG_LEN:
        raise CryptoError("payload terenkripsi terlalu pendek")
    nonce = blob[:_GCM_NONCE_LEN]
    tag = blob[-_GCM_TAG_LEN:]
    ciphertext = blob[_GCM_NONCE_LEN:-_GCM_TAG_LEN]
    return _aes_256_gcm(False, key, nonce, ciphertext, aad, tag)


# --------------------------------------------------------------------------
# Transport Tailscale (HTTP lokal HP, perilaku v1.1.2)
# --------------------------------------------------------------------------

class TransportError(Exception):
    """Kegagalan transport Tailscale (pesan siap tampil, tanpa secret)."""


class Session:
    """Satu koneksi HTTP keep-alive ke Muse Touch (langsung atau via proxy)."""

    def __init__(self, host, port, token, via_proxy, timeout):
        self.host = host
        self.port = port
        self.token = token
        self.via_proxy = via_proxy
        self.timeout = timeout
        self.conn = None
        self.proxy = None
        if via_proxy:
            raw = os.environ.get("HTTPS_PROXY") or os.environ.get("https_proxy") or ""
            if not raw:
                sys.exit("--via-proxy butuh env HTTPS_PROXY (proxy runtime Muse)")
            # Proxy tunnel Tailscale = proxy runtime yang sama, port diganti 3130.
            base = raw.rsplit(":", 1)[0]
            parsed = urlparse(base if "://" in base else "http://" + base)
            self.proxy = (parsed.hostname, 3130)

    def _connect(self):
        if self.proxy:
            self.conn = http.client.HTTPConnection(
                self.proxy[0], self.proxy[1], timeout=self.timeout)
        else:
            self.conn = http.client.HTTPConnection(
                self.host, self.port, timeout=self.timeout)

    def request(self, method, path, payload=None, auth=True, retry=True):
        """Kirim request, pakai ulang koneksi. Sambung ulang sekali bila
        putus HANYA bila retry (perintah idempoten); perintah non-idempoten
        tidak pernah dikirim dua kali."""
        body = json.dumps(payload).encode() if payload is not None else None
        headers = {"Connection": "keep-alive"}
        if body is not None:
            headers["Content-Type"] = "application/json"
        if auth:
            headers["Authorization"] = f"Bearer {self.token}"
        target = f"http://{self.host}:{self.port}{path}" if self.proxy else path
        attempts = 2 if retry else 1
        last_error = None
        for _attempt in range(attempts):
            try:
                if self.conn is None:
                    self._connect()
                self.conn.request(method, target, body=body, headers=headers)
                resp = self.conn.getresponse()
                data = resp.read()
                if resp.will_close:
                    self.close()
                return resp.status, dict(resp.getheaders()), data
            except (http.client.HTTPException, OSError) as e:
                last_error = e
                self.close()
        raise TransportError(
            f"Tidak bisa menghubungi {self.host}:{self.port}: {last_error}\n"
            "Periksa: HP online di Tailscale, aplikasi Muse Touch aktif, "
            "server menyala, dan IP/port benar.")

    def cmd(self, payload):
        status, _headers, data = self.request(
            "POST", "/cmd", payload, retry=is_idempotent(payload))
        try:
            return json.loads(data.decode())
        except (ValueError, UnicodeDecodeError):
            raise TransportError(f"HTTP {status}: {data[:200]!r}")

    def health(self):
        _status, _headers, data = self.request("GET", "/health", auth=False)
        return json.loads(data.decode())

    def screenshot_raw(self, payload):
        status, headers, data = self.request("POST", "/screenshot/raw", payload)
        if status != 200:
            try:
                return json.loads(data.decode()), None
            except (ValueError, UnicodeDecodeError):
                raise TransportError(f"HTTP {status}: {data[:200]!r}")
        meta = {
            "ok": True,
            "format": "webp",
            "width_px": int(headers.get("X-Width", 0)),
            "height_px": int(headers.get("X-Height", 0)),
            "bytes": int(headers.get("X-Bytes", len(data))),
            "quality": int(headers.get("X-Quality", 0)),
        }
        return meta, data

    def close(self):
        if self.conn is not None:
            try:
                self.conn.close()
            except Exception:
                pass
            self.conn = None


# --------------------------------------------------------------------------
# Transport relay Cloudflare (envelope opak terenkripsi E2E)
# --------------------------------------------------------------------------

class RelayError(Exception):
    """Kegagalan relay. kind: http|timeout|conn|protocol|crypto|config.
    status: kode HTTP bila ada. uncertain: perintah mungkin sudah jalan."""

    def __init__(self, message, kind="http", status=None, uncertain=False):
        super().__init__(message)
        self.kind = kind
        self.status = status
        self.uncertain = uncertain


class BinaryResult:
    """Hasil biner terdekripsi: meta JSON + payload (WebP)."""

    def __init__(self, meta, data):
        self.meta = meta
        self.data = data


def read_relay_file(relay_dir, name, required=True):
    path = Path(relay_dir) / name
    try:
        value = path.read_text(encoding="utf-8").strip()
    except OSError:
        if required:
            raise RelayError(f"file relay tidak ada: {path}", kind="config")
        return ""
    if required and not value:
        raise RelayError(f"file relay kosong: {path}", kind="config")
    return value


class RelayClient:
    """HTTPS keep-alive ke Worker relay; isi perintah/hasil terenkripsi E2E."""

    def __init__(self, relay_dir, device, timeout):
        self.device = device
        self.timeout = timeout
        self.url = read_relay_file(relay_dir, ".url").rstrip("/")
        self.client_token = read_relay_file(relay_dir, ".client_token")
        pairing_secret = read_relay_file(relay_dir, ".pairing_secret")
        self.key = derive_relay_key(pairing_secret)
        parsed = urlparse(self.url if "://" in self.url else "https://" + self.url)
        self.scheme = parsed.scheme or "https"
        self.host = parsed.hostname
        if not self.host:
            raise RelayError(f"URL relay tidak valid di {relay_dir}/.url",
                             kind="config")
        self.port = parsed.port or (443 if self.scheme == "https" else 80)
        self.base_path = parsed.path.rstrip("/")
        self.conn = None
        self._ssl_ctx = ssl.create_default_context() if self.scheme == "https" else None

    def _proxy(self):
        """Proxy runtime (HTTPS_PROXY) bila ada dan host tidak di NO_PROXY.
        Di VM Muse egress langsung diblokir; relay dicapai via CONNECT.
        Ini proxy HTTPS biasa, bukan tunnel Tailscale port 3130."""
        raw = os.environ.get("HTTPS_PROXY") or os.environ.get("https_proxy") or ""
        if not raw:
            return None
        no_proxy = os.environ.get("NO_PROXY") or os.environ.get("no_proxy") or ""
        host = (self.host or "").lower()
        for entry in no_proxy.split(","):
            entry = entry.strip().lower().lstrip(".")
            if entry and (entry == "*" or host == entry
                          or host.endswith("." + entry)):
                return None
        parsed = urlparse(raw if "://" in raw else "http://" + raw)
        if not parsed.hostname:
            return None
        # Host wajib di CONNECT: proxy egress runtime menolak tunnel
        # tanpa Host (http.client tidak menambahkannya sendiri).
        headers = {"User-Agent": "muse-touch-client/2.0",
                   "Host": f"{self.host}:{self.port}",
                   "Proxy-Connection": "Keep-Alive"}
        if parsed.username:
            from urllib.parse import unquote
            cred = f"{unquote(parsed.username)}:{unquote(parsed.password or '')}"
            headers["Proxy-Authorization"] = "Basic " + base64.b64encode(
                cred.encode()).decode("ascii")
        return parsed.hostname, parsed.port or 8080, headers

    def _connect(self):
        # Socket diberi kelonggaran di atas timeout_ms envelope agar
        # respons 504 dari Worker sempat diterima.
        sock_timeout = self.timeout + 5
        if self.scheme == "https":
            proxy = self._proxy()
            if proxy:
                # Koneksi ke proxy, tunnel CONNECT ke relay (SNI = relay).
                self.conn = http.client.HTTPSConnection(
                    proxy[0], proxy[1], timeout=sock_timeout,
                    context=self._ssl_ctx)
                self.conn.set_tunnel(self.host, self.port, headers=proxy[2])
            else:
                self.conn = http.client.HTTPSConnection(
                    self.host, self.port, timeout=sock_timeout,
                    context=self._ssl_ctx)
        else:
            self.conn = http.client.HTTPConnection(
                self.host, self.port, timeout=sock_timeout)

    def close(self):
        if self.conn is not None:
            try:
                self.conn.close()
            except Exception:
                pass
            self.conn = None

    def _request(self, method, path, body=None):
        """Satu percobaan saja (tanpa retry transport: perintah
        non-idempoten tidak boleh terkirim dua kali)."""
        # User-Agent wajib: UA bawaan Python kena blokir bot Cloudflare (403/1010).
        headers = {"Connection": "keep-alive",
                   "User-Agent": "muse-touch-client/2.0",
                   "Authorization": f"Bearer {self.client_token}"}
        if body is not None:
            headers["Content-Type"] = "application/json"
        try:
            if self.conn is None:
                self._connect()
            self.conn.request(method, path, body=body, headers=headers)
            resp = self.conn.getresponse()
            data = resp.read()
            resp_headers = dict(resp.getheaders())
            if resp.will_close:
                self.close()
            return resp.status, resp_headers, data
        except (TimeoutError, socket.timeout) as e:
            self.close()
            raise RelayError(f"relay timeout: {e}", kind="timeout",
                             uncertain=True)
        except (http.client.HTTPException, OSError, ssl.SSLError) as e:
            self.close()
            raise RelayError(f"koneksi relay gagal: {e}", kind="conn",
                             uncertain=True)

    @staticmethod
    def _error_message(status, data):
        try:
            obj = json.loads(data.decode())
            if isinstance(obj, dict) and obj.get("error"):
                return f"relay HTTP {status}: {obj['error']}"
        except (ValueError, UnicodeDecodeError):
            pass
        return f"relay HTTP {status}: {data[:200]!r}"

    def health(self):
        """GET /health?device= dengan client token -> (dict, latency_ms)."""
        path = f"{self.base_path}/health?device={quote(self.device)}"
        start = time.monotonic()
        status, _headers, data = self._request("GET", path)
        latency_ms = round((time.monotonic() - start) * 1000)
        if status != 200:
            raise RelayError(self._error_message(status, data), status=status)
        try:
            obj = json.loads(data.decode())
        except (ValueError, UnicodeDecodeError):
            raise RelayError(f"health relay bukan JSON: {data[:200]!r}",
                             kind="protocol", status=status)
        if not isinstance(obj, dict):
            raise RelayError("health relay bukan objek JSON",
                             kind="protocol", status=status)
        return obj, latency_ms

    def cmd(self, payload):
        """Kirim perintah terenkripsi -> dict hasil, atau BinaryResult
        untuk hasil biner (screenshot raw)."""
        cmd_id = str(uuid.uuid4())
        plaintext = json.dumps(
            {"ts": int(time.time() * 1000), "cmd": payload},
            ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        aad = f"{self.device}|cmd|{cmd_id}".encode("utf-8")
        blob = aes_gcm_encrypt(self.key, os.urandom(_GCM_NONCE_LEN),
                               plaintext, aad)
        body = json.dumps({
            "type": "enc",
            "id": cmd_id,
            "payload": base64.b64encode(blob).decode("ascii"),
            "timeout_ms": int(self.timeout * 1000),
        }).encode("utf-8")
        path = f"{self.base_path}/cmd?device={quote(self.device)}"
        status, _headers, data = self._request("POST", path, body)
        if status != 200:
            # 503: HP tidak terhubung, perintah pasti belum jalan.
            # 502/504/lainnya: status perintah tidak jelas.
            raise RelayError(self._error_message(status, data), status=status,
                             uncertain=status != 503)
        if data[:1] == b"{":
            raise RelayError(
                "respons relay plaintext JSON, bukan envelope terenkripsi "
                "(Worker masih protokol lama?)",
                kind="protocol", status=status, uncertain=True)
        aad_result = f"{self.device}|result|{cmd_id}".encode("utf-8")
        try:
            plain = aes_gcm_decrypt(self.key, data, aad_result)
        except CryptoError as e:
            raise RelayError(f"dekripsi hasil relay gagal: {e}",
                             kind="crypto", status=status, uncertain=True)
        return self._parse_result(plain)

    @staticmethod
    def _parse_result(plain):
        if plain[:1] == b"{":
            try:
                obj = json.loads(plain.decode("utf-8"))
            except (ValueError, UnicodeDecodeError) as e:
                raise RelayError(f"hasil relay JSON rusak: {e}",
                                 kind="protocol", uncertain=True)
            return obj if isinstance(obj, dict) else {"ok": True, "result": obj}
        if len(plain) < 4:
            raise RelayError("hasil biner relay terlalu pendek",
                             kind="protocol", uncertain=True)
        header_len = int.from_bytes(plain[:4], "big")
        if 4 + header_len > len(plain):
            raise RelayError("header hasil biner relay melebihi payload",
                             kind="protocol", uncertain=True)
        try:
            meta = json.loads(plain[4:4 + header_len].decode("utf-8"))
        except (ValueError, UnicodeDecodeError) as e:
            raise RelayError(f"header hasil biner relay rusak: {e}",
                             kind="protocol", uncertain=True)
        if not isinstance(meta, dict):
            meta = {"meta": meta}
        return BinaryResult(meta, plain[4 + header_len:])


# --------------------------------------------------------------------------
# Router: relay dulu, fallback Tailscale sesuai idempotensi
# --------------------------------------------------------------------------

class Router:
    def __init__(self, relay, session, relay_only=False):
        self.relay = relay          # RelayClient | None
        self.session = session      # Session (Tailscale) | None
        self.relay_only = relay_only

    @property
    def can_fallback(self):
        return self.relay is not None and self.session is not None \
            and not self.relay_only

    def _fallback_allowed(self, payload, err):
        if not self.can_fallback:
            return False
        if err.status == 503:
            return True  # HP tidak terhubung: perintah pasti belum jalan
        if not is_idempotent(payload):
            return False  # status tidak jelas: jangan ulangi
        return err.kind in ("timeout", "conn") or err.status in (502, 503, 504)

    @staticmethod
    def _mark(result, via, relay_error=None):
        if isinstance(result, dict):
            result = dict(result)
            result["_via"] = via
            if relay_error:
                result["_relay_error"] = relay_error
        return result

    def cmd(self, payload):
        """Jalankan perintah -> dict hasil (sudah ditandai _via).
        Hasil biner diubah jadi meta + image_base64."""
        if payload.get("action") == "__screenshot_raw":
            meta, image = self.screenshot(payload)
            if image is not None:
                meta = dict(meta)
                meta["image_base64"] = base64.b64encode(image).decode("ascii")
            return meta
        if self.relay is None:
            return self._mark(self.session.cmd(payload), "tailscale")
        try:
            result = self.relay.cmd(payload)
        except RelayError as e:
            if self._fallback_allowed(payload, e):
                return self._mark(self.session.cmd(payload), "tailscale",
                                  relay_error=str(e))
            raise
        if isinstance(result, BinaryResult):
            meta = dict(result.meta)
            meta.setdefault("ok", True)
            meta["image_base64"] = base64.b64encode(result.data).decode("ascii")
            return self._mark(meta, "relay")
        return self._mark(result, "relay")

    def screenshot(self, payload):
        """payload action screenshot/__screenshot_raw -> (meta, image|None),
        meta ditandai _via. Lewat relay memakai __screenshot_raw biner."""
        if self.relay is None:
            meta, image = self.session.screenshot_raw(payload)
            return self._mark(meta, "tailscale"), image
        raw_payload = {"action": "__screenshot_raw"}
        for field in ("width", "quality", "crop", "preset", "label", "step"):
            if payload.get(field) is not None:
                raw_payload[field] = payload[field]
        try:
            result = self.relay.cmd(raw_payload)
        except RelayError as e:
            if self._fallback_allowed(raw_payload, e):
                meta, image = self.session.screenshot_raw(payload)
                return self._mark(meta, "tailscale", relay_error=str(e)), image
            raise
        if isinstance(result, BinaryResult):
            meta = dict(result.meta)
            meta.setdefault("ok", True)
            meta.setdefault("format", "webp")
            meta.setdefault("bytes", len(result.data))
            return self._mark(meta, "relay"), result.data
        # HP menjawab JSON (mis. error): tidak ada gambar.
        return self._mark(result, "relay"), None

    def health(self):
        """Health perintah biasa: relay dulu, fallback Tailscale."""
        if self.relay is None:
            return self._mark(self.session.health(), "tailscale")
        try:
            obj, _latency = self.relay.health()
            return self._mark(obj, "relay")
        except RelayError as e:
            if self.can_fallback and (e.kind in ("timeout", "conn")
                                      or e.status in (502, 503, 504)):
                return self._mark(self.session.health(), "tailscale",
                                  relay_error=str(e))
            raise

    def close(self):
        if self.relay is not None:
            self.relay.close()
        if self.session is not None:
            self.session.close()


def relay_error_result(err, payload=None):
    result = {"ok": False, "error": str(err), "_via": "relay"}
    if err.status is not None:
        result["relay_status"] = err.status
    if err.uncertain and payload is not None and not is_idempotent(payload):
        result["uncertain"] = True
        result["error"] += (" — status perintah non-idempoten tidak jelas "
                            "(mungkin sudah jalan), TIDAK diulang lewat "
                            "Tailscale; periksa layar sebelum mengulang manual")
    return result


# --------------------------------------------------------------------------
# CLI
# --------------------------------------------------------------------------

def add_common(subparser):
    subparser.add_argument("--label", help="teks status overlay, mis. 'Tap tombol Filter'")
    subparser.add_argument("--step", type=int, help="indeks to-do overlay (0-based)")
    subparser.add_argument("--animate-ms", type=int, default=None,
                           help="durasi animasi kursor (default 80, 0=tanpa animasi)")


def decorate(payload, args):
    if getattr(args, "label", None):
        payload["label"] = args.label
    if isinstance(getattr(args, "step", None), int):
        payload["step"] = args.step
    if getattr(args, "animate_ms", None) is not None:
        payload["animate_ms"] = args.animate_ms
    return payload


def print_json(obj):
    print(json.dumps(obj, indent=2, ensure_ascii=False))


def parse_crop(text):
    parts = [float(v) for v in text.split(",")]
    if len(parts) != 4:
        sys.exit("--crop harus x1,y1,x2,y2")
    return {"x1": parts[0], "y1": parts[1], "x2": parts[2], "y2": parts[3]}


def parse_points(text):
    """--points "x,y;x,y;..." -> [[x,y],...] ternormalisasi 0-1000."""
    points = []
    for chunk in text.replace(" ", "").split(";"):
        if not chunk:
            continue
        parts = chunk.split(",")
        if len(parts) != 2:
            sys.exit('--points harus "x,y;x,y;..."')
        points.append([float(parts[0]), float(parts[1])])
    return points


def load_points(args):
    if args.points:
        points = parse_points(args.points)
    elif args.file:
        with open(args.file, encoding="utf-8") as f:
            data = json.load(f)
        points = data.get("points", data) if isinstance(data, dict) else data
    else:
        sys.exit("path butuh --points atau file JSON titik")
    if not isinstance(points, list) or len(points) < 2:
        sys.exit("path butuh minimal 2 titik [[x,y],...]")
    if len(points) > 2000:
        sys.exit("path maks 2000 titik")
    return points


def sanitize(obj):
    """Buang field yang tampak seperti secret dari hasil sebelum dicetak."""
    if isinstance(obj, dict):
        return {k: sanitize(v) for k, v in obj.items()
                if not any(s in k.lower()
                           for s in ("token", "secret", "password"))}
    if isinstance(obj, list):
        return [sanitize(v) for v in obj]
    return obj


def build_parser():
    p = argparse.ArgumentParser(
        description=f"Client Muse Touch v{VERSION} (relay E2E + fallback Tailscale)")
    p.add_argument("--host", help="IP Tailscale HP, mis. 100.x.x.x "
                                  "(tidak wajib bila --relay)")
    p.add_argument("--port", type=int, default=8765)
    p.add_argument("--token", default=os.environ.get("MUSE_TOUCH_TOKEN", ""),
                   help="token Muse Touch dari aplikasi (atau env MUSE_TOUCH_TOKEN)")
    p.add_argument("--via-proxy", action="store_true",
                   help="lewat proxy tunnel Tailscale Muse (HTTPS_PROXY port 3130)")
    p.add_argument("--timeout", type=float, default=20)
    p.add_argument("--relay", action="store_true",
                   help="coba relay Cloudflare terenkripsi dulu, fallback "
                        "Tailscale bila --host diberikan")
    p.add_argument("--relay-only", action="store_true",
                   help="hanya relay, tanpa fallback Tailscale (implikasi --relay)")
    p.add_argument("--device", default=DEFAULT_DEVICE,
                   help=f"device_id relay (default {DEFAULT_DEVICE})")
    p.add_argument("--relay-dir",
                   default=str(Path(__file__).resolve().parent / "relay"),
                   help="folder konfigurasi relay (.url, .client_token, "
                        ".device_token, .pairing_secret)")
    p.add_argument("--session", action="store_true",
                   help="mode sesi keep-alive: baca perintah JSON per baris dari stdin, "
                        "cetak hasil JSON per baris")
    sub = p.add_subparsers(dest="command")

    sub.add_parser("health", help="cek server hidup")
    sub.add_parser("relay-health",
                   help="health relay + device_connected + latency ms")
    sub.add_parser("relay-provision",
                   help="kirim konfigurasi relay ke HP lewat Tailscale "
                        "(butuh --host dan token Muse Touch)")
    s = sub.add_parser("state", help="keadaan HP dan aplikasi foreground"); add_common(s)
    s = sub.add_parser("cancel", aliases=["stop"],
                       help="force-stop: batalkan batch/perintah yang sedang "
                            "jalan dan yang antre sebelum cancel")
    add_common(s)
    s = sub.add_parser("tree", help="struktur layar JSON terprune"); add_common(s)
    s.add_argument("--compact", action="store_true", help="tanpa bounds_px/depth (lebih ramping)")
    s.add_argument("--texts-only", action="store_true",
                   help="hanya node berteks/deskripsi, tanpa class (paling ramping)")

    s = sub.add_parser("snapshot", help="state+tree (+screenshot) dalam satu request")
    add_common(s)
    s.add_argument("--compact", action="store_true")
    s.add_argument("--fast", action="store_true",
                   help="v1.6: state inti + texts_only, payload paling ramping")
    s.add_argument("--texts-only", action="store_true")
    s.add_argument("--screenshot", action="store_true", help="sertakan screenshot")
    s.add_argument("-o", "--output", default="layar.webp")
    s.add_argument("--width", type=int, default=240,
                   help="default 240 deteksi; pakai 420 untuk baca teks")
    s.add_argument("--quality", type=int, default=40)
    s.add_argument("--crop", help="x1,y1,x2,y2 ternormalisasi 0-1000")

    s = sub.add_parser("screenshot", help="screenshot WebP (biner raw; lewat relay terenkripsi)")
    add_common(s)
    s.add_argument("-o", "--output", default="layar.webp")
    s.add_argument("--width", type=int, default=240,
                   help="default 240 deteksi objek; 420 untuk baca teks/harga")
    s.add_argument("--quality", type=int, default=40)
    s.add_argument("--preset", choices=["detect", "read"],
                   help="detect=240/q40, read=420/q50")
    s.add_argument("--crop", help="x1,y1,x2,y2 ternormalisasi 0-1000")
    s.add_argument("--base64", action="store_true",
                   help="pakai perintah screenshot biasa (base64) bila raw tidak tersedia")

    s = sub.add_parser("overlay-set", help="mulai tugas/to-do di overlay")
    s.add_argument("title")
    s.add_argument("--step", action="append", default=[], dest="steps",
                   help="langkah to-do (boleh diulang)")
    s.add_argument("--current", type=int, default=0)

    s = sub.add_parser("overlay-step", help="perbarui status langkah to-do")
    s.add_argument("index", type=int)
    s.add_argument("status", choices=["active", "done", "failed", "pending"])
    s.add_argument("--note")

    s = sub.add_parser("overlay-note", help="baris status bebas di overlay")
    s.add_argument("text")
    sub.add_parser("overlay-clear", help="sembunyikan panel overlay")

    s = sub.add_parser("batch", help="jalankan banyak perintah dari file JSON dalam satu request")
    s.add_argument("file", help="file JSON: array perintah, atau {commands:[...],delay_ms:N}")
    s.add_argument("--delay-ms", type=int, default=None)
    s.add_argument("--stop-on-error", action=argparse.BooleanOptionalAction,
                   default=None,
                   help="berhenti pada kegagalan pertama (default HP: ya); "
                        "--no-stop-on-error untuk lanjut terus")

    s = sub.add_parser("tap", help="tap koordinat 0-1000"); add_common(s)
    s.add_argument("x", type=float); s.add_argument("y", type=float)

    s = sub.add_parser("longpress", help="tekan lama koordinat 0-1000"); add_common(s)
    s.add_argument("x", type=float); s.add_argument("y", type=float)
    s.add_argument("--duration-ms", type=int, default=600)

    s = sub.add_parser("swipe", help="swipe x1 y1 x2 y2 (0-1000)"); add_common(s)
    s.add_argument("x1", type=float); s.add_argument("y1", type=float)
    s.add_argument("x2", type=float); s.add_argument("y2", type=float)
    s.add_argument("--duration-ms", type=int, default=300)

    s = sub.add_parser("scroll", help="gulir tengah layar"); add_common(s)
    s.add_argument("direction", choices=["up", "down", "left", "right"])

    s = sub.add_parser("click-text", help="klik node berdasarkan teks/deskripsi"); add_common(s)
    s.add_argument("text")
    s.add_argument("--exact", action="store_true")
    s.add_argument("--wait-ms", type=int, default=0,
                   help="tunggu teks muncul di HP sampai N ms sebelum klik")

    s = sub.add_parser("set-text", help="isi kolom editable yang sedang fokus"); add_common(s)
    s.add_argument("text")

    s = sub.add_parser("path", help="polyline stroke satu gestur mulus (menggambar)")
    add_common(s)
    s.add_argument("file", nargs="?",
                   help="file JSON titik: [[x,y],...] atau {points:[...]}")
    s.add_argument("--points", help='"x,y;x,y;..." ternormalisasi 0-1000')
    s.add_argument("--duration-ms", type=int, default=None,
                   help="durasi total gestur (default proporsional titik)")
    s.add_argument("--no-smooth", action="store_true",
                   help="lineTo persis tanpa smoothing quadTo")

    s = sub.add_parser("find-text", help="cari teks di layar, hanya node cocok")
    add_common(s)
    s.add_argument("text")
    s.add_argument("--exact", action="store_true")
    s.add_argument("--limit", type=int, default=20)

    s = sub.add_parser("wait-text", help="tunggu teks muncul (polling di HP)")
    add_common(s)
    s.add_argument("text")
    s.add_argument("--exact", action="store_true")
    s.add_argument("--timeout-ms", type=int, default=10000,
                   help="maks 50000 (di bawah batas relay 55 dtk)")

    s = sub.add_parser("launch", help="buka aplikasi langsung by package"); add_common(s)
    s.add_argument("package", help="mis. com.google.android.youtube")
    s.add_argument("--wait-ms", type=int, default=8000,
                   help="tunggu sampai foreground (0=tanpa tunggu)")

    s = sub.add_parser("open-url", help="buka URL di browser/aplikasi"); add_common(s)
    s.add_argument("url")
    s.add_argument("--package", help="paksa aplikasi tujuan")

    s = sub.add_parser("wait-package", help="tunggu package jadi foreground")
    add_common(s)
    s.add_argument("package")
    s.add_argument("--timeout-ms", type=int, default=10000)

    s = sub.add_parser("global", help="aksi global Android"); add_common(s)
    s.add_argument("name", choices=["back", "home", "recents", "notifications"])
    return p


def main() -> int:
    p = build_parser()
    args = p.parse_args()
    if not args.session and not args.command:
        p.error("pilih subcommand atau --session")

    # Perintah panjang (wait/batch/path) butuh timeout transport di atas
    # durasi eksekusi di HP; relay sendiri membatasi 55 dtk.
    if args.command in ("wait-text", "wait-package"):
        args.timeout = max(args.timeout, min(args.timeout_ms, 50000) / 1000 + 10)
    elif args.command in ("launch", "click-text") and getattr(args, "wait_ms", 0):
        args.timeout = max(args.timeout, min(args.wait_ms, 50000) / 1000 + 10)
    elif args.command == "wait-text-x":
        args.timeout = max(args.timeout, min(args.timeout_ms, 50000) / 1000 + 10)
    elif args.command == "path" and args.duration_ms:
        args.timeout = max(args.timeout, min(args.duration_ms, 30000) / 1000 + 10)
    elif args.command in ("batch",) or args.session:
        args.timeout = max(args.timeout, 60)

    use_relay = args.relay or args.relay_only or args.command == "relay-health"
    provision = args.command == "relay-provision"

    if provision and not args.host:
        p.error("relay-provision butuh --host (lewat Tailscale)")
    if not provision and not use_relay and not args.host:
        p.error("butuh --host (Tailscale) dan/atau --relay")
    # Token Muse Touch wajib bila jalur Tailscale adalah satu-satunya jalur
    # atau untuk provision; health Tailscale tidak butuh token.
    direct_only = not use_relay or provision
    if direct_only and args.command not in ("health", "relay-health") \
            and not args.token:
        sys.exit("Token kosong: pakai --token atau env MUSE_TOUCH_TOKEN")

    relay = None
    session = None
    try:
        if use_relay and not provision:
            relay = RelayClient(args.relay_dir, args.device, args.timeout)
        # Session Tailscale: jalur utama, fallback, atau provision.
        want_session = provision or not use_relay or (
            args.host and not args.relay_only and args.command != "relay-health")
        if want_session and args.host:
            if args.token or args.command == "health":
                session = Session(args.host, args.port, args.token,
                                  args.via_proxy, args.timeout)
            else:
                print("Peringatan: token Muse Touch kosong, fallback "
                      "Tailscale nonaktif.", file=sys.stderr)
        router = Router(relay, session, relay_only=args.relay_only)
        try:
            return run(args, router, relay, session)
        finally:
            router.close()
    except RelayError as e:
        print_json(relay_error_result(e))
        return 1
    except TransportError as e:
        sys.exit(str(e))


def run(args, router, relay, session) -> int:
    if args.session:
        for line in sys.stdin:
            line = line.strip()
            if not line:
                continue
            try:
                payload = json.loads(line)
            except ValueError:
                print(json.dumps({"ok": False, "error": "baris bukan JSON"}),
                      flush=True)
                continue
            if not isinstance(payload, dict) or "action" not in payload:
                print(json.dumps({"ok": False,
                                  "error": "perintah harus objek JSON dengan action"}),
                      flush=True)
                continue
            try:
                result = router.cmd(payload)
            except RelayError as e:
                result = relay_error_result(e, payload)
            except TransportError as e:
                result = {"ok": False, "error": str(e), "_via": "tailscale"}
            print(json.dumps(result, ensure_ascii=False), flush=True)
        return 0

    if args.command == "relay-health":
        obj, latency_ms = relay.health()
        result = {
            "ok": bool(obj.get("ok", True)),
            "device": args.device,
            "device_connected": obj.get("device_connected"),
            "latency_ms": latency_ms,
            "relay_host": relay.host,
            "health": obj,
            "_via": "relay",
        }
        print_json(result)
        return 0 if result["ok"] else 1

    if args.command == "relay-provision":
        payload = {
            "action": "relay_config",
            "url": read_relay_file(args.relay_dir, ".url").rstrip("/"),
            "device_id": args.device,
            "device_token": read_relay_file(args.relay_dir, ".device_token"),
            "pairing_secret": read_relay_file(args.relay_dir, ".pairing_secret"),
            "enabled": True,
        }
        result = sanitize(session.cmd(payload))
        if isinstance(result, dict):
            result = dict(result)
            result["_via"] = "tailscale"
            result["device_id"] = args.device
            result["relay_host"] = urlparse(
                payload["url"] if "://" in payload["url"]
                else "https://" + payload["url"]).hostname
            result["enabled"] = True
        print_json(result)
        return 0 if isinstance(result, dict) and result.get("ok") else 1

    if args.command == "health":
        result = router.health()
        print_json(result)
        return 0 if result.get("ok", True) else 1

    if args.command == "screenshot":
        w, q = args.width, args.quality
        if args.preset == "read": w, q = 420, 50
        if args.preset == "detect": w, q = 240, 40
        payload = decorate({"action": "screenshot", "width": w,
                            "quality": q}, args)
        if args.crop:
            payload["crop"] = parse_crop(args.crop)
        if args.base64:
            result = router.cmd(payload)
            if result.get("ok") and result.get("image_base64"):
                image = base64.b64decode(result.pop("image_base64"))
                with open(args.output, "wb") as f:
                    f.write(image)
                result["saved_to"] = args.output
            print_json(result)
            return 0 if result.get("ok") else 1
        meta, image = router.screenshot(payload)
        if image is not None:
            with open(args.output, "wb") as f:
                f.write(image)
            meta["saved_to"] = args.output
        print_json(meta)
        return 0 if meta.get("ok") else 1

    if args.command == "snapshot":
        payload = decorate({"action": "snapshot", "compact": args.compact,
                            "fast": args.fast, "texts_only": args.texts_only,
                            "include_screenshot": args.screenshot,
                            "width": args.width, "quality": args.quality}, args)
        if args.crop:
            payload["crop"] = parse_crop(args.crop)
        result = router.cmd(payload)
        shot = result.get("screenshot") if isinstance(result, dict) else None
        if isinstance(shot, dict) and shot.get("image_base64"):
            with open(args.output, "wb") as f:
                f.write(base64.b64decode(shot.pop("image_base64")))
            shot["saved_to"] = args.output
        print_json(result)
        return 0 if result.get("ok") else 1

    if args.command == "batch":
        with open(args.file, encoding="utf-8") as f:
            data = json.load(f)
        if isinstance(data, list):
            payload = {"action": "batch", "commands": data}
        else:
            payload = {"action": "batch",
                       "commands": data.get("commands") or data.get("steps") or []}
            if data.get("delay_ms") is not None:
                payload["delay_ms"] = data["delay_ms"]
            if data.get("stop_on_error") is not None:
                payload["stop_on_error"] = data["stop_on_error"]
            for k in ("trim_results", "compact_results", "then",
                      "settle_ms", "fast", "texts_only", "compact"):
                if data.get(k) is not None:
                    payload[k] = data[k]
        if args.delay_ms is not None:
            payload["delay_ms"] = args.delay_ms
        if args.stop_on_error is not None:
            payload["stop_on_error"] = args.stop_on_error
        try:
            result = router.cmd(payload)
        except RelayError as e:
            print_json(relay_error_result(e, payload))
            return 1
        print_json(result)
        return 0 if result.get("ok") else 1

    payloads = {
        "state": lambda: {"action": "state"},
        "cancel": lambda: {"action": "cancel", "source": "client"},
        "stop": lambda: {"action": "cancel", "source": "client"},
        "tree": lambda: {"action": "tree", "compact": args.compact,
                         "texts_only": args.texts_only},
        "overlay-set": lambda: {"action": "overlay_set", "title": args.title,
                                "steps": args.steps, "current": args.current},
        "overlay-step": lambda: {"action": "overlay_step", "index": args.index,
                                 "status": args.status,
                                 **({"note": args.note} if args.note else {})},
        "overlay-note": lambda: {"action": "overlay_note", "text": args.text},
        "overlay-clear": lambda: {"action": "overlay_clear"},
        "tap": lambda: {"action": "tap", "x": args.x, "y": args.y},
        "longpress": lambda: {"action": "longpress", "x": args.x, "y": args.y,
                              "duration_ms": args.duration_ms},
        "swipe": lambda: {"action": "swipe", "x1": args.x1, "y1": args.y1,
                          "x2": args.x2, "y2": args.y2,
                          "duration_ms": args.duration_ms},
        "scroll": lambda: {"action": "scroll", "direction": args.direction},
        "click-text": lambda: {"action": "click_text", "text": args.text,
                               "exact": args.exact, "wait_ms": args.wait_ms},
        "launch": lambda: {"action": "launch_app", "package": args.package,
                           "wait_ms": args.wait_ms},
        "open-url": lambda: {"action": "open_url", "url": args.url,
                             **({"package": args.package} if args.package else {})},
        "wait-package": lambda: {"action": "wait_for_package",
                                 "package": args.package,
                                 "timeout_ms": args.timeout_ms},
        "set-text": lambda: {"action": "set_text", "text": args.text},
        "path": lambda: {"action": "path", "points": load_points(args),
                         **({"duration_ms": args.duration_ms}
                            if args.duration_ms is not None else {}),
                         **({"smooth": False} if args.no_smooth else {})},
        "find-text": lambda: {"action": "find_text", "text": args.text,
                              "exact": args.exact, "limit": args.limit},
        "wait-text": lambda: {"action": "wait_for_text", "text": args.text,
                              "exact": args.exact,
                              "timeout_ms": args.timeout_ms},
        "global": lambda: {"action": "global", "name": args.name},
    }
    payload = decorate(payloads[args.command](), args)
    try:
        result = router.cmd(payload)
    except RelayError as e:
        print_json(relay_error_result(e, payload))
        return 1
    print_json(result)
    return 0 if result.get("ok") else 1


if __name__ == "__main__":
    raise SystemExit(main())
