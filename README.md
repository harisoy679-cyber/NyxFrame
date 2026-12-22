# NyxFrame 3.5.1

**Frame the Night.** Aplikasi kamera astrofotografi Android berbasis Camera2.

## Fitur
- Preview kamera belakang dengan grid dan histogram sederhana.
- Mode Astro untuk eksposur panjang dengan pemecahan menjadi beberapa frame sesuai batas sensor.
- Kontrol shutter, ISO, fokus manual, dan white balance jika didukung perangkat.
- Pemilihan kamera belakang lain jika tersedia.
- Capture RAW_SENSOR dan penyimpanan DNG bila perangkat menyediakan output RAW; jika tidak, aplikasi menggunakan JPEG.
- Penyelarasan bintang sederhana berbasis translasi pada frame RAW.
- Mean stacking dasar dan penyimpanan ke Pictures/NyxFrame (Android 10+).

## Batasan penting
- Target shutter panjang dapat dibagi menjadi beberapa eksposur; ini bukan satu eksposur native panjang.
- Penyelarasan saat ini hanya translasi sederhana; belum mengoreksi rotasi, skala, distorsi optik, atau star trails.
- Stacking menggunakan mean sederhana. Sigma clipping, dark/flat/bias calibration, hot-pixel rejection, dan pipeline debayer/warna khusus belum tersedia.
- Untuk DNG hasil stacking, metadata sensor berasal dari frame terakhir. Kompatibilitas DNG dan kualitas hasil harus diuji pada perangkat fisik.
- Tidak ada pemilih format manual; format dipilih otomatis sesuai dukungan RAW_SENSOR perangkat.
- Opsi paksa eksposur panjang tidak dijamin diterima oleh semua sensor.
- GitHub Actions build bukan pengganti uji kamera pada perangkat Android sebenarnya.

## Build
Workflow **Android CI** membangun APK release saat ada push ke `main`. Proyek menggunakan Android Gradle Plugin 8.2.0, Gradle 8.2, dan Java 17.
