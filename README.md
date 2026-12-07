# SiagaMesh

Aplikasi mesh offline Android (BLE + Wi-Fi Direct) untuk situasi bencana, RT, dan keluarga. Menyambungkan HP ke HP tanpa BTS, pulsa, atau internet: chat grup, tombol SOS, dan absen sekali tekan.

Arah produk dekat Covatom, tetapi UI dan kode dibuat sendiri — bukan salinan merek atau asetnya.

**Status:** Fase 2 (grup + QR) — buat grup, undang lewat QR, dan chat grup terenkripsi (AES-GCM) antar HP lewat BLE. SOS dan absen belum ada.

## Build

Butuh JDK 17+ dan Android SDK (platform 36).

```bash
./gradlew assembleDebug        # app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest    # tes unit logika profil & izin
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Stack

- Native Kotlin + Android View biasa (bukan Jetpack Compose, bukan Flutter)
- minSdk 24 (Android 7+)
- Package: `dev.kukerjain.siagamesh`
- Target APK di bawah 3 MB, ringan di HP RAM 2 GB
- Transport: BLE mesh + Wi-Fi Direct
- Crypto: `javax.crypto` bawaan (AES-256-GCM per grup, key pair ECDH P-256 per perangkat)
- QR: ZXing core (satu-satunya library) + camera2 untuk memindai

## Keamanan grup (batas MVP)

- Undangan QR berisi channel key grup. Siapa pun yang memindainya bisa masuk dan membaca grup, jadi tunjukkan hanya ke orang yang dipercaya. Cocok untuk RT atau keluarga, bukan grup terbuka.
- Semua paket (hello, chat, ack) dienkripsi dan header-nya ikut diautentikasi. Paket dari grup lain atau yang diubah dibuang.
- Semua anggota berbagi satu key, jadi anggota bisa menyamar sebagai anggota lain. Tanda tangan per pengirim belum ada.
- Channel key dan private key perangkat disimpan di penyimpanan privat app (backup dimatikan), belum di Android Keystore.
- Pesan lama yang diputar ulang setelah app restart belum dideteksi.

## Fitur per fase

### MVP

- Chat grup
- Buat / join grup via QR
- SOS
- Absen sekali tekan
- Daftar anggota + radar

### V2

- Pengumuman
- DM terenkripsi (prompt Percayai)
- Mode jembatan / relay
- SOS tombol volume 5x
- Senter SOS
- Titik kumpul + kompas
- Kartu medis
- Kontak SMS darurat
- Hemat baterai

### V3

- Walkie-talkie push-to-talk
- Voice note
- Kirim foto / video / file via Wi-Fi Direct
- Peta offline
- Cari korban / keluarga
- Tag Bluetooth iTag (~30 m; AirTag/SmartTag tidak didukung)
- Panduan P3K offline

### V4

- Web posko via Wi-Fi lokal
- LoRa / Meshtastic

## Dokumentasi

Spesifikasi produk lengkap ada di [docs/PRD.md](docs/PRD.md).
