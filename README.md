# SiagaMesh

Aplikasi mesh offline Android untuk situasi bencana, RT, dan keluarga. Menyambungkan HP ke HP lewat Bluetooth, tanpa BTS, pulsa, Wi-Fi, atau internet: SOS ke semua HP di sekitar, chat grup, dan absen sekali tekan.

Arah produk dekat Covatom, tetapi UI dan kode dibuat sendiri — bukan salinan merek atau asetnya.

**Status:** Fase 3+ (SOS publik + relay) — SOS ke semua HP SiagaMesh di sekitar tanpa grup, relay sampai 7 hop, simpan-teruskan SOS 6 jam, undangan grup tanpa QR, chat grup terenkripsi, dan absen. Wi-Fi Direct belum ada; desain mengandaikan kondisi terburuk: hanya Bluetooth.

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
- Target APK di bawah 3 MB (batas keras 5 MB), ringan di HP RAM 2 GB. APK rilis sekarang sekitar 170 KB.
- Transport: BLE (advertise + scan + GATT). Wi-Fi Direct menyusul.
- Crypto: `javax.crypto` bawaan (AES-256-GCM per grup; key pair P-256 per perangkat untuk tanda tangan ECDSA dan ECDH)
- QR: ZXing core (satu-satunya library) + camera2 untuk memindai

## Cara pesan sampai (kondisi terburuk: hanya Bluetooth)

- **SOS publik.** Tombol SOS ada di beranda dan tidak butuh grup. Semua HP SiagaMesh di sekitar menerima alarm, termasuk orang yang bukan anggota grupmu.
- **Relay 7 hop.** Setiap HP meneruskan paket sekali (dedupe `msgId`), dengan jeda acak 10–150 ms dan batas laju per koneksi. Paket grup ikut diteruskan HP yang bukan anggota, tanpa bisa dibaca.
- **Simpan-teruskan.** SOS dan pembatalannya disimpan di HP penerima selama 6 jam dan diberikan ke setiap HP baru yang ditemui, jadi orang yang berjalan ikut membawa SOS. Data ini bertahan walau app dimatikan sistem atau HP restart.
- **SOS kita sendiri** juga disimpan lebih dulu. Bila Bluetooth mati atau izin belum ada, SOS dikirim otomatis begitu mesh hidup. SOS diulang tiap 4 detik selama 2 menit, lalu tiap 30 detik sampai 6 jam atau dibatalkan.
- **Tetap hidup.** Mesh hidup lagi setelah HP restart. Mesh hanya butuh izin Bluetooth; notifikasi yang ditolak tidak mematikan mesh. Beranda menampilkan peringatan bila Bluetooth mati, Lokasi mati (Android 11 ke bawah), HP tidak bisa memancar, notifikasi atau layar penuh tidak diizinkan, atau optimasi baterai masih aktif, lengkap dengan panduan per merek (Xiaomi, Oppo/realme, Vivo, Infinix/Tecno, Samsung, Huawei).

Simulasi kasar (45 HP di satu RT, 30% HP dimatikan OEM): bila semua orang di dalam rumah, relay saja hanya menjangkau sekitar 3% HP karena tembok memutus jaringan, dan simpan-teruskan menaikkannya ke sekitar 64%. Di luar rumah atau di titik kumpul, relay menaikkan jangkauan dari sekitar 17% ke 100%. Karena itu layar SOS menyarankan pindah ke tempat terbuka bila aman. Angka ini perlu dibuktikan dengan uji lapangan.

## Keamanan (batas MVP)

- **Paket publik** (SOS, ack SOS, pembatalan, hello publik, undangan) tidak dienkripsi tapi ditandatangani ECDSA P-256. Paket yang diubah atau diaku orang lain dibuang dan tidak diteruskan. Hanya key yang sama dengan pengirim SOS yang bisa membatalkannya.
- **Nama di SOS adalah klaim sendiri.** Siapa pun bisa membuat key baru dan mengirim SOS palsu atas nama apa pun. Kode HP (sidik public key) ditampilkan supaya dua orang bernama sama bisa dibedakan. Banjir dibatasi 1 SOS baru per key per 10 detik dan 20 SOS baru per menit.
- **Pemutaran ulang:** SOS ditolak bila waktunya lebih dari 7 jam lalu atau lebih dari 1 jam ke depan menurut jam HP penerima, dan `msgId` yang sudah diproses disimpan permanen. Akibatnya HP pengirim yang jamnya meleset lebih dari 1 jam ke depan atau lebih dari 7 jam ke belakang tidak bisa mengirim SOS.
- **Privasi:** hello publik dan SOS memuat nama, ID perangkat, dan public key tanpa enkripsi, jadi HP bisa dikenali oleh siapa pun yang memindai Bluetooth di sekitar.
- **Grup:** channel key AES-256-GCM per grup; semua paket grup dienkripsi dan header-nya diautentikasi. Semua anggota berbagi satu key, jadi anggota bisa menyamar sebagai anggota lain.
- **Undangan tanpa QR:** anggota mana pun memilih HP di sekitar (tetangga langsung yang sudah mengirim hello publik), lalu kode grup dienkripsi ECDH + HKDF ke public key HP itu. Titik kurva diperiksa supaya ECDH tidak bisa dipakai untuk serangan kurva palsu. Kedua HP menampilkan kode 4 angka yang sama; bila berbeda, undangan sampai ke HP lain (mis. orang yang memakai nama palsu) dan harus ditolak. Undangan QR dan tempel kode tetap ada sebagai cadangan.
- Channel key dan private key disimpan di penyimpanan privat app (backup dimatikan), belum di Android Keystore.

## SOS dan absen

- SOS ditekan tahan 1 detik lalu dikonfirmasi. Ketuk dua kali langsung membuka konfirmasi bagi pengguna pembaca layar.
- Penerima mengirim ack bertanda tangan (3 hop), jadi pengirim melihat berapa HP yang sudah menerima.
- Penerima mendapat alarm (stream alarm sistem + getar) dan layar penuh, juga di atas layar kunci bila izin layar penuh diberikan. Alarm berhenti saat dimatikan, saat pengirim membatalkan, atau otomatis setelah 3 menit supaya baterai tidak habis. SOS yang sudah dimatikan tidak berbunyi lagi walau dibawa HP lain.
- SOS memuat persen baterai pengirim. Lokasi belum dikirim.
- Absen hanya bisa dimulai ketua grup dan ikut di-relay. Anggota boleh mengubah jawaban; jawaban terakhir yang dihitung. Anggota yang belum pernah terlihat di grup (belum ada hello) tidak muncul di daftar "belum jawab" sampai terlihat.
- Riwayat chat masih di memori saja dan hilang bila app dimatikan sistem.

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
