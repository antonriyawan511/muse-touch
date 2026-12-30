# Rancangan Sisi Android — Klien Relay Cloudflare

Dokumen desain saja, **belum implementasi**. APK Muse Touch yang terpasang
(v1.1.2) tidak diubah oleh prototipe ini.

## Tujuan

Muse Touch menjaga satu koneksi WebSocket keluar ke relay Cloudflare
(`wss://muse-touch-relay.<subdomain>.workers.dev/ws?device=<id>`), menerima
perintah yang sama persis dengan yang sekarang masuk lewat HTTP server lokal
(port 8765 via Tailscale), menjalankannya lewat jalur eksekusi yang sudah ada
(`TouchAccessibilityService.execute`), dan mengirim hasil kembali lewat
WebSocket yang sama. Server HTTP lokal + Tailscale tetap hidup sebagai
fallback.

## Klien WebSocket: tanpa library eksternal

Aplikasi saat ini murni Java tanpa library eksternal (~62 KB). Pilihan:

1. **Implementasi RFC 6455 minimal sendiri (direkomendasikan).**
   Di atas `SSLSocket` (TLS dari platform, verifikasi sertifikat bawaan):
   - Handshake HTTP Upgrade dengan `Sec-WebSocket-Key`, validasi
     `Sec-WebSocket-Accept`, header `Authorization: Bearer <token perangkat>`.
   - Frame keluar wajib di-mask (klien), frame masuk tidak di-mask.
   - Dukung opcode teks (0x1), biner (0x2), close (0x8), ping (0x9),
     pong (0xA), dan fragmentasi pesan masuk (continuation 0x0) sampai
     batas 1 MiB.
   - Perkiraan ~300–450 baris Java, satu file `RelayClient.java`.
     Risiko: bug protokol; mitigasi dengan tes terhadap Worker lokal
     (`wrangler dev`) dan relay sungguhan sebelum rilis.
2. **Library Java-WebSocket** (org.java-websocket): matang, tapi menambah
   dependensi + ukuran APK dan permukaan audit. OkHttp lebih besar lagi.
   Hanya dipilih bila implementasi manual terbukti bermasalah.

## Siklus koneksi

- **Reconnect backoff eksponensial + jitter**: 1, 2, 4, 8, … maks 60 detik,
  reset setelah koneksi stabil >30 detik. Reconnect segera saat jaringan
  kembali (callback `ConnectivityManager.NetworkCallback`) dan saat layar
  menyala.
- **Heartbeat**: kirim teks persis `{"type":"ping"}` tiap 25 detik; Worker
  menjawab `{"type":"pong"}` lewat auto-response tanpa membangunkan Durable
  Object. Dua pong hilang berturut-turut → anggap mati, reconnect.
  Interval 25 detik menjaga NAT mapping operator seluler tetap hidup tanpa
  boros baterai.
- **Satu koneksi aktif**: relay menutup koneksi lama (kode 4001) bila HP
  menyambung lagi; klien yang menerima 4001 tidak reconnect agresif
  (kemungkinan ada instans lain), cukup backoff panjang.
- **Antrean perintah**: perintah yang sedang berjalan saat koneksi putus
  tidak diulang otomatis (tap bisa dobel); hasil yang gagal terkirim
  dibuang, Muse menerima 502/timeout dari relay dan memutuskan sendiri.

## Foreground service & baterai

- Koneksi persisten butuh proses yang tidak dibunuh Android: jalankan
  sebagai **foreground service** dengan notifikasi persisten kecil
  ("Muse Touch relay terhubung") yang juga berfungsi sebagai indikator
  jujur bagi user bahwa HP bisa dikontrol dari jauh, plus tombol Putuskan.
- Android 14+ mewajibkan tipe FGS; yang cocok `dataSync`
  (izin `FOREGROUND_SERVICE_DATA_SYNC`), perlu diverifikasi terhadap
  kebijakan Play — tidak relevan untuk sideload, tapi tipe yang salah bisa
  membuat service gagal start di Android 15/16.
- Tanpa wake lock: heartbeat + socket cukup; Doze bisa menunda heartbeat
  saat HP idle lama, relay akan menganggap putus dan reconnect terjadi saat
  HP bangun. Itu perilaku yang diterima (hemat baterai > selalu siap).
- Minta pengecualian optimasi baterai hanya bila user mengaktifkan relay,
  dengan penjelasan; jangan diam-diam.
- Saklar di MainActivity: Relay Cloudflare ON/OFF, status koneksi,
  kolom URL relay + token perangkat (disimpan di SharedPreferences
  terenkripsi bila memungkinkan; minimal tidak ditampilkan penuh).

## Enkripsi ujung-ke-ujung (wajib sebelum data sensitif)

Relay publik tidak boleh bisa membaca perintah, isi layar, atau screenshot.

- **Kunci terpisah dari token relay.** Token relay hanya untuk autentikasi
  ke Worker; operator Worker yang memegang secret token tidak boleh bisa
  mendekripsi. Kunci E2E adalah rahasia pairing yang hanya ada di HP dan
  di sisi Muse, tidak pernah dikirim ke relay.
- Turunan kunci: `HKDF-SHA256(rahasia pairing, salt="muse-touch-relay-v1",
  info="aes-gcm")` → kunci AES-256.
- Setiap pesan (perintah Muse→HP dan hasil HP→Muse, termasuk payload
  screenshot biner) dienkripsi **AES-GCM**: nonce acak 96-bit per pesan
  (ditempel di depan ciphertext), tag 128-bit.
- Amplop terenkripsi yang lewat relay:
  `{"type":"enc","id":"<uuid>","nonce":"<base64>","data":"<base64>"}`
  untuk JSON; untuk biner, frame biner yang sama dengan payload ciphertext
  dan header hanya berisi `id` + `enc:true`.
- **AAD** (data terautentikasi, tidak terenkripsi): `device_id + arah
  (cmd/result) + id perintah`, mencegah relay menukar/mengulang pesan
  antarperangkat atau antararah.
- **Anti-replay**: id perintah UUID sekali pakai; HP menyimpan cache id
  terakhir (mis. 256) dan menolak duplikat; sertakan timestamp di dalam
  plaintext dan tolak selisih >5 menit.
- Konsekuensi: Worker tidak lagi bisa membedakan hasil JSON vs biner dari
  isi — cukup dari jenis frame; metadata screenshot ikut terenkripsi di
  dalam plaintext, header `X-Meta-*` hilang. Itu diterima.
- Rotasi rahasia pairing = pairing ulang manual (tampilkan QR/kode di HP,
  Muse memasukkannya sekali), terpisah dari rotasi token relay.

Tahap prototipe latency boleh plaintext dengan token saja **hanya** untuk
perintah tidak sensitif (health/state), lalu E2E sebelum screenshot/isi
layar lewat relay.

## Fallback ke Tailscale

- Kedua jalur hidup berdampingan: relay untuk kecepatan, HTTP lokal via
  Tailscale sebagai cadangan yang sudah terbukti.
- Sisi Muse memilih jalur: coba relay dulu (timeout pendek, mis. 3 detik
  untuk perintah ringan); gagal/timeout/503 → ulangi lewat Tailscale,
  kecuali perintah yang tidak idempoten dan statusnya tidak jelas
  (mis. tap yang mungkin sudah tereksekusi) — untuk itu laporkan
  ketidakpastian, jangan asal mengulang.
- Circuit breaker sederhana: 3 kegagalan relay beruntun → pakai Tailscale
  selama 5 menit sebelum mencoba relay lagi.
- Overlay status di HP menyebut jalur yang dipakai ("via relay" /
  "via Tailscale") agar user tahu.

## Urutan implementasi yang disarankan

1. Deploy relay + tes latency dengan klien WebSocket desktop (belum Android)
   untuk membuktikan hipotesis 100–300 ms.
2. `RelayClient.java` plaintext + saklar ON/OFF + status di MainActivity,
   perintah health/state saja.
3. Semua perintah + hasil biner screenshot.
4. Enkripsi E2E + pairing.
5. Fallback otomatis + circuit breaker di sisi Muse.
