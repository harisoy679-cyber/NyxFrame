# 🌌 NyxFrame 3.0.0 Expert

**Frame the Night.** Aplikasi kamera astrofotografi Android dengan kontrol Camera2.

## Fitur pada build ini
- Preview kamera belakang dalam layout portrait.
- Kontrol target shutter 1–45 detik, dibagi menjadi beberapa frame sesuai batas sensor.
- Kontrol ISO dan fokus manual jika didukung perangkat.
- Capture burst JPEG dengan indikator progres.
- Mean stacking dasar dari frame JPEG yang berhasil diterima.
- Hasil disimpan ke `Pictures/NyxFrame` pada Android 10 ke atas.
- Preview kamera dipulihkan setelah proses capture.
- Bilah status dan navigasi Android tetap terlihat.

## Batasan
- Output saat ini JPEG; jalur DNG/RAW belum diimplementasikan secara aktif.
- Stacking yang tersedia adalah rata-rata piksel (mean stack), **belum** melakukan star alignment, sigma-clipping, dark-frame calibration, atau registrasi bintang. Karena itu hasil belum setara aplikasi stacking astrofotografi khusus.
- Shutter target panjang dibagi menjadi beberapa frame. Ini bukan satu eksposur native panjang dan tidak menjamin bintang tetap titik tanpa tracking.
- Resolusi frame untuk proses stack dibatasi agar penggunaan memori lebih aman pada perangkat dengan RAM terbatas.
- Build CI bukan pengganti pengujian kamera pada perangkat fisik. Periksa hasil GitHub Actions sebelum memasang APK.

## Build
Workflow **Android CI** membangun satu APK release untuk setiap push ke `main`.

## Quick start
1. Buka repositori ini di Android Studio.
2. Sinkronkan Gradle.
3. Jalankan pada perangkat Android dan berikan izin kamera.
