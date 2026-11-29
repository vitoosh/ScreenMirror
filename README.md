# DrumCam

Remote kamera lokal: **POCO** (di tripod) merekam, **Redmi** jadi monitor + tombol REC/STOP lewat browser.
Semua jalan di Wi-Fi rumah. Tanpa akun, tanpa subscription, tanpa ADB.

## Ambil APK
1. Buka tab **Actions** di repo ini, pilih run **Build APK** terbaru yang hijau.
2. Download artifact **DrumCam-apk** (zip), ekstrak, dapat `app-debug.apk`.
3. Kirim ke POCO dan install (izinkan "install dari sumber tidak dikenal").

Build lokal (kalau ada Android Studio / SDK): `./gradlew assembleDebug`.

## Pakai
1. POCO dan Redmi tersambung ke **Wi-Fi yang sama**.
2. Buka **DrumCam** di POCO, izinkan **Kamera** dan **Mikrofon**.
3. Layar POCO menampilkan alamat, misalnya `http://192.168.1.7:8080`.
4. Di Redmi, buka alamat itu di **Chrome**.
5. Atur framing lewat preview, lalu tekan tombol merah untuk **REC** dan tekan lagi untuk **STOP**.
6. File tersimpan di POCO: `Movies/DrumCam/DrumCam_yyyyMMdd_HHmmss.mp4` (muncul di Galeri).

## Penting
- **App DrumCam di POCO harus tetap terbuka.** Jangan tekan tombol power atau pindah app, karena kamera akan berhenti.
  Pakai tombol **Redupkan layar** di POCO untuk hemat baterai dan mengurangi panas.
- Ganti 1080p/4K hanya bisa saat tidak merekam.
- Orientasi file mengikuti posisi POCO saat REC ditekan.
- Atur timeout layar Redmi agak lama (Setelan > Layar) supaya nggak mati saat monitoring.
- Kalau preview macet, ketuk area preview untuk menyambung ulang.
