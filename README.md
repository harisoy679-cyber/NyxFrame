# 🌌 NyxFrame 3.0.0 Expert

**Frame the Night.** Antarmuka kamera astrofotografi Android bergaya Expert RAW dengan kontrol Camera2.

## Fitur yang tersedia pada build ini
- Preview kamera belakang.
- Kontrol shutter target 1–45 detik melalui beberapa frame sesuai batas eksposur sensor.
- Kontrol ISO dan fokus manual.
- Capture burst JPEG dengan indikator progres.
- Bilah status dan navigasi Android tetap terlihat.

## Batasan yang perlu diketahui
- Jalur capture saat ini menghasilkan JPEG dari ImageReader, **belum DNG/RAW**.
- Capture burst belum melakukan star alignment, sigma-clipping, atau stacking astrofotografi. UI melaporkan jumlah frame yang berhasil diterima, bukan hasil stack.
- Shutter aktual per frame dibatasi oleh kemampuan sensor yang dilaporkan perangkat. Waktu target yang lebih panjang dibagi menjadi beberapa frame; hasilnya tidak setara dengan satu eksposur native panjang.
- Belum dinyatakan lolos uji perangkat fisik. Periksa hasil GitHub Actions sebelum memasang APK.

## Build
Workflow **Android CI** membangun APK debug dan release untuk setiap push ke `main`.

## Quick start
1. Buka repositori ini di Android Studio.
2. Sinkronkan Gradle.
3. Jalankan di perangkat Android dengan izin kamera.
