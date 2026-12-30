# Muse Touch

> **English summary:** Muse Touch is a small, pure-Java Android app that lets an
> AI agent (or any program you authorize) operate your own phone through an
> Accessibility Service: tap, swipe, read the UI tree, take screenshots, and run
> batched automation steps, with a visible on-screen status overlay and a STOP
> button. Commands travel over an end-to-end encrypted Cloudflare Worker relay
> (AES-256-GCM) or a private Tailscale connection. You build the APK yourself,
> deploy your own relay, and keep every token and key on your own devices.

Muse Touch adalah aplikasi Android kecil (Java murni, tanpa Gradle) yang
memberi kendali sentuh kepada AI agent atas HP Android milikmu sendiri lewat
**Accessibility Service**: tap, swipe, scroll, baca UI tree, screenshot, dan
batch automation, lengkap dengan overlay status yang terlihat di layar dan
tombol STOP. Cocok untuk agent yang perlu mengoperasikan aplikasi HP sungguhan
(misalnya belanja, menggambar, atau menguji aplikasi) dengan persetujuan dan
pengawasan pemilik HP.

## Fitur

- **Gestur lengkap** — tap, swipe, scroll, long-press, dan `path` polyline
  (satu gestur mulus sampai 2000 titik, untuk menggambar tanpa ratusan
  round-trip).
- **UI tree** — baca struktur layar (teks, bounds, klikabilitas) sehingga agent
  bisa menekan tombol berdasarkan teks, bukan tebakan koordinat.
  `find_text` / `wait_for_text` mencari teks di HP dan hanya mengembalikan node
  yang cocok.
- **Screenshot hemat** — WebP terkompresi dengan preset `detect` (240px,
  deteksi objek/layout) dan `read` (420px, teks/harga), plus crop 0–1000.
- **Batch automation** — sampai 200 perintah dalam satu round-trip, langkah
  kondisional (`if_text` / `unless_text` / `if_package`), `sleep`,
  `launch_app`, `open_url`, dan observasi `then:"snapshot"` dalam round-trip
  yang sama.
- **Overlay transparan** — pill status kecil di bawah layar menunjukkan apa
  yang sedang dikerjakan agent, kursor animasi terlihat bergerak, dan tombol
  **■ STOP** muncul selama perintah berjalan.
- **Force-stop** — perintah `cancel`/`stop` menghentikan batch yang sedang
  jalan dan yang antre.
- **Dua jalur koneksi** — relay Cloudflare terenkripsi ujung-ke-ujung
  (utama) dan server HTTP lokal lewat jaringan privat Tailscale (cadangan).
- **Ringan** — APK di bawah 100 KB, Java murni, tanpa library pihak ketiga.

## Arsitektur singkat

```
AI agent / muse_touch.py ──HTTPS──▶ Cloudflare Worker relay ──WebSocket──▶ HP (Muse Touch)
        │                                                              ▲
        └────────────── Tailscale (jaringan privat, cadangan) ─────────┘
```

- **Aplikasi Android** (`src/id/muse/touch/`) menjalankan Accessibility
  Service, server HTTP lokal (port 8765), klien relay WebSocket, dan overlay.
- **Relay** (`relay/worker.js`) adalah Cloudflare Worker + Durable Object yang
  hanya meneruskan envelope terenkripsi; relay tidak bisa membaca isi perintah.
- **Client** (`muse_touch.py`) adalah CLI Python tanpa dependensi untuk
  mengirim perintah dari komputer/server agent.

Enkripsi relay memakai **AES-256-GCM** dengan kunci turunan HKDF dari
*pairing secret* yang hanya ada di HP dan di sisi agent — secret itu tidak
pernah dikirim ke relay.

## Cara build APK

Syarat: **JDK 17** dan **Android SDK** (platform `android-34`,
build-tools `34.0.0`).

```bash
export JAVA_HOME=/path/ke/jdk17
export ANDROID_HOME=/path/ke/android-sdk
./build.sh
```

Hasilnya `muse-touch.apk` di folder proyek. Script ini memakai `aapt2`,
`javac`, `d8`, `zipalign`, dan `apksigner` langsung, tanpa Gradle.

Saat build pertama, `build.sh` membuat **keystore signing milikmu sendiri**
(`keystore.jks` + `keystore.pass`) secara lokal. Simpan baik-baik dan jangan
pernah di-commit — keduanya sudah masuk `.gitignore`. APK yang ditandatangani
keystore berbeda tidak bisa menimpa instalasi lama, jadi pakai keystore yang
sama untuk update berikutnya.

## Cara install & aktifkan

1. Salin `muse-touch.apk` ke HP dan install (izinkan install dari sumber
   tidak dikenal bila diminta).
2. Buka aplikasi Muse Touch, lalu aktifkan layanannya di
   **Pengaturan → Aksesibilitas → Muse Touch**.
3. Aplikasi menampilkan alamat server lokal dan **token akses**. Token ini
   adalah kunci kendali HP-mu — jangan bagikan ke siapa pun.
4. (Opsional, untuk relay) izinkan notifikasi saat menyalakan saklar relay;
   koneksi relay dijaga foreground service dengan notifikasi persisten.

## Cara pairing relay (deploy Worker sendiri)

Setiap pengguna men-deploy relay-nya sendiri di akun Cloudflare-nya; tidak ada
server bersama. Panduan lengkap ada di [`relay/README.md`](relay/README.md).
Ringkasnya:

```bash
cd relay
npx wrangler deploy
npx wrangler secret put RELAY_DEVICE_TOKEN   # token acak panjang, untuk HP
npx wrangler secret put RELAY_CLIENT_TOKEN   # token acak lain, untuk agent
```

Buat token acak misalnya dengan `openssl rand -hex 32`. Dua token harus
berbeda. Setelah Worker ter-deploy, provisioning ke HP dilakukan lewat jalur
Tailscale terautentikasi (`muse_touch.py relay-provision`), dan konfigurasi di
HP tersimpan terenkripsi Android Keystore. Desain protokolnya didokumentasikan
di [`relay/ANDROID-DESIGN.md`](relay/ANDROID-DESIGN.md).

Tanpa relay pun Muse Touch tetap bisa dipakai lewat **Tailscale**: install
Tailscale di HP dan di mesin agent, lalu arahkan client ke IP Tailscale HP
(port 8765).

## Cara pakai muse_touch.py

```bash
# Cek keadaan HP (lewat relay, fallback Tailscale)
./muse_touch.py --relay --host 100.x.x.x --via-proxy state

# Snapshot layar ringkas (state + UI tree teks)
./muse_touch.py --relay snapshot --fast

# Buka aplikasi dan tekan tombol berdasarkan teks
./muse_touch.py --relay launch com.google.android.youtube
./muse_touch.py --relay click-text "Komentar"

# Screenshot preset baca (teks/harga)
./muse_touch.py --relay screenshot --preset read

# Hentikan batch yang sedang berjalan
./muse_touch.py --relay cancel
```

Token dan konfigurasi relay dibaca dari file lokal di samping client
(`.host`, `.token`, `relay/.url`, `relay/.client_token`,
`relay/.pairing_secret`) atau environment variable. Semua file itu rahasia
pribadi dan sudah masuk `.gitignore` — jangan pernah di-commit atau dibagikan.

## Keamanan

- **Token akses = kunci HP.** Siapa pun yang memegang token dan bisa menjangkau
  server/relay dapat mengoperasikan HP. Perlakukan seperti kata sandi.
- Relay hanya melihat envelope terenkripsi AES-256-GCM; operator relay tidak
  bisa membaca atau mengubah perintah tanpa pairing secret.
- Server HTTP lokal hanya aman di jaringan privat (Tailscale). **Jangan**
  mengekspos port 8765 ke internet publik.
- Overlay status dan tombol STOP selalu terlihat selama agent bekerja, dan
  layanan bisa dimatikan kapan pun dari Pengaturan Aksesibilitas.
- Ganti token kapan pun dari aplikasi; token lama langsung tidak berlaku.
- Gunakan hanya pada HP milikmu sendiri atau dengan izin eksplisit pemiliknya.

## Keterbatasan

- Membutuhkan Android dengan Accessibility Service (minSdk 29 / Android 10+).
- Gestur yang sudah ter-dispatch ke Android tidak bisa ditarik kembali;
  `cancel` menghentikan langkah berikutnya.
- Aplikasi yang memblokir screenshot (FLAG_SECURE, misalnya sebagian aplikasi
  perbankan) akan menghasilkan screenshot kosong/hitam.
- Latensi tergantung jaringan; screenshot adalah jalur data paling lambat,
  jadi utamakan UI tree dan batch.
- Ini alat personal/prototipe, bukan produk komersial; gunakan dengan
  tanggung jawab sendiri.

## Lisensi

[MIT](LICENSE) © 2026 Muse Touch contributors.
