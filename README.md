# SiagaMesh

Aplikasi mesh offline Android (BLE + Wi-Fi Direct) untuk situasi bencana, RT, dan keluarga. Menyambungkan HP ke HP tanpa BTS, pulsa, atau internet: chat grup, tombol SOS, dan absen sekali tekan.

Arah produk dekat Covatom, tetapi UI dan kode dibuat sendiri — bukan salinan merek atau asetnya.

**Status:** Fase 3 (SOS + absen) — chat grup terenkripsi, tombol SOS dengan alarm di semua HP grup, dan absen sekali tekan oleh ketua. Relay jarak jauh dan Wi-Fi Direct belum ada.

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

## SOS dan absen (batas MVP)

- SOS ditekan tahan 1 detik lalu dikonfirmasi, diulang tiap 4 detik selama 2 menit atau sampai dihentikan, dan langsung dikirim ke koneksi baru. Penerima mengonfirmasi otomatis, jadi pengirim melihat berapa HP yang sudah menerima.
- Penerima mendapat alarm (stream alarm sistem + getar) dan layar penuh, juga di atas layar kunci bila izin layar penuh diberikan. Alarm berhenti saat dimatikan, atau otomatis setelah 3 menit supaya baterai tidak habis.
- Menghentikan SOS hanya menghentikan pengulangan. Alarm di HP yang sudah menerima tetap bunyi sampai mereka matikan; belum ada pesan pembatalan.
- Penerima menahan SOS baru dari pengirim yang sama kalau datang kurang dari 10 detik setelah sebelumnya.
- Absen hanya bisa dimulai ketua grup. Anggota boleh mengubah jawaban; jawaban terakhir yang dihitung. Anggota yang belum pernah terlihat di grup (belum ada hello) tidak muncul di daftar "belum jawab" sampai terlihat.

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
