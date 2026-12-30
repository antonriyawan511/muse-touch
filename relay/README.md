# Muse Touch Relay (Cloudflare) — Prototipe

Relay perintah Muse Touch lewat Cloudflare Worker + Durable Object, sebagai
pembanding jalur Tailscale yang saat ini ~1 detik/perintah.

```
HP (Muse Touch) --WebSocket keluar (persisten)--> Cloudflare Worker/DO
Muse            --HTTPS POST /cmd---------------> Cloudflare Worker/DO
```

HP yang membuka koneksi keluar, jadi tidak perlu IP publik/port forwarding di
HP. Muse mengirim perintah HTTPS; Worker meneruskannya lewat WebSocket yang
sudah terbuka dan menunggu respons HP (korelasi per `id` perintah).

**Status: prototipe. Belum di-deploy, APK belum diubah.** Sisi Android masih
rancangan di [ANDROID-DESIGN.md](ANDROID-DESIGN.md).

## File

| File | Isi |
|---|---|
| `worker.js` | Worker + Durable Object `RelayRoom` (satu ruangan per perangkat) |
| `wrangler.toml` | Contoh konfigurasi deploy |
| `test/worker.test.mjs` | Tes lokal fungsi murni (`node --test "test/*.test.mjs"`) |
| `ANDROID-DESIGN.md` | Rancangan klien WebSocket Android + enkripsi E2E |

## Endpoint

| Endpoint | Siapa | Keterangan |
|---|---|---|
| `GET /health` | publik | Hanya `{ok:true}`, tanpa info perangkat |
| `GET /health?device=<id>` | Muse | `{ok, device_connected}` |
| `GET /ws?device=<id>` | HP | Upgrade WebSocket (satu koneksi aktif; yang baru menggantikan lama) |
| `POST /cmd?device=<id>` | Muse | Body JSON perintah; menunggu respons HP |

Autentikasi semua endpoint selain `GET /health` polos:
header `Authorization: Bearer <token>`, dengan dua token berbeda:

- `RELAY_DEVICE_TOKEN` — dipakai HP untuk `/ws`
- `RELAY_CLIENT_TOKEN` — dipakai Muse untuk `/cmd` dan status

Body `POST /cmd` dua bentuk:

```json
{"action":"state"}
{"cmd":{"action":"tap","x":500,"y":700},"timeout_ms":10000}
```

Respons:

- Hasil JSON dari HP dikembalikan apa adanya (HTTP 200; `ok:false` di body
  berarti perintahnya yang gagal, bukan transport-nya).
- Hasil biner (screenshot WebP) dikembalikan sebagai body biner dengan
  `Content-Type` dari HP dan metadata di header `X-Meta-*`
  (mis. `X-Meta-width`). Frame WebSocket biner memakai header JSON kecil
  + payload mentah, overhead ~100 byte, bukan base64 (+33%).
- Header `X-Relay-Rtt-Ms` berisi waktu Worker→HP→Worker.
- HP tidak terhubung → `503`; timeout → `504`; HP putus di tengah → `502`.

Batas ukuran: body perintah 64 KiB; pesan WebSocket dari HP 1 MiB
(screenshot 540px WebP hanya ~30–60 KB).

## Cara deploy (nanti, butuh akun Cloudflare user)

Prasyarat: Node.js + Wrangler (`npm install -g wrangler` atau `npx wrangler`).

1. Login, salah satu:
   - `wrangler login` (OAuth lewat browser), atau
   - API token Cloudflare dengan scope **Workers Scripts: Edit** dan
     **Durable Objects** (di dashboard: My Profile → API Tokens →
     template "Edit Cloudflare Workers", lalu pastikan izin Durable Objects
     ikut; nama persis izinnya perlu diverifikasi di dashboard saat itu).
     Set sebagai environment variable `CLOUDFLARE_API_TOKEN` (+
     `CLOUDFLARE_ACCOUNT_ID` bila diminta).
2. Dari folder ini: `wrangler deploy`
   (membaca `wrangler.toml`; migrasi Durable Object `v1` berjalan otomatis).
3. Set dua secret (token acak panjang, **berbeda**, jangan pakai token
   Muse Touch/Tailscale yang sudah ada):
   ```
   wrangler secret put RELAY_DEVICE_TOKEN
   wrangler secret put RELAY_CLIENT_TOKEN
   ```
   Buat token acak misalnya dengan `openssl rand -hex 32`.
4. Catat URL hasil deploy, bentuknya
   `https://muse-touch-relay.<subdomain>.workers.dev`.

Jangan pernah menulis token ke `wrangler.toml`, repo, atau chat.

## Biaya / plan (perlu diverifikasi saat deploy)

Dari pengetahuan saat prototipe ini ditulis — **cek ulang di dashboard/
dokumentasi Cloudflare sebelum deploy**, karena plan dan limit berubah:

- Durable Objects dengan penyimpanan **SQLite-backed** (yang dipakai
  `new_sqlite_classes` di `wrangler.toml`) tersedia di **Workers Free plan**
  sejak 2025, dengan limit harian (request, durasi, storage). Untuk satu HP
  dan pemakaian pribadi, kemungkinan besar masih di dalam kuota gratis.
- WebSocket hibernation membuat Durable Object tidak ditagih durasi saat
  idle menunggu pesan; heartbeat ping dijawab otomatis runtime.
- Bila kuota gratis terlampaui, Workers Paid mulai sekitar US$5/bulan
  (angka ini juga perlu diverifikasi).

## Tes latency (setelah deploy + HP terhubung)

Tanpa HP pun endpoint bisa dicek:

```bash
BASE=https://muse-touch-relay.<subdomain>.workers.dev
curl -s $BASE/health
# {"ok":true,"app":"muse-touch-relay"}

# Status perangkat (butuh token Muse):
curl -s -H "Authorization: Bearer $RELAY_CLIENT_TOKEN" \
  "$BASE/health?device=redmi9"

# Perintah (HP harus sudah terhubung WebSocket):
time curl -s -H "Authorization: Bearer $RELAY_CLIENT_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"action":"state"}' "$BASE/cmd?device=redmi9"
```

Ukur beberapa kali dan ambil median, lalu bandingkan dengan jalur Tailscale
saat ini (health ~0,92 dtk, state ~1,15 dtk, screenshot 540px ~1,97 dtk).
Header `X-Relay-Rtt-Ms` memisahkan waktu relay↔HP dari waktu Muse↔relay.
Perkiraan awal relay 100–300 ms/perintah adalah hipotesis, bukan janji —
yang menentukan hasil ukur di jaringan user.

## Keamanan

- Relay adalah endpoint publik: siapa pun yang tahu URL bisa mencoba,
  jadi token panjang + acak itu wajib, dan dua token dipisah agar token HP
  yang bocor tidak bisa dipakai mengirim perintah.
- **Relay melihat plaintext** perintah dan hasil, termasuk screenshot dan
  isi layar. Untuk pemakaian serius wajib enkripsi ujung-ke-ujung
  (dirancang di ANDROID-DESIGN.md) dengan kunci yang tidak pernah dikirim
  ke relay.
- `GET /health` polos sengaja tidak membocorkan status perangkat.
- Rotasi token = `wrangler secret put` ulang + update di HP/Muse.
- Fallback Tailscale tetap dipertahankan di rancangan Android bila relay mati.
