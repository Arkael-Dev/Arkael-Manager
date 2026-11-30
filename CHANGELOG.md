# Changelog

All notable changes to Arkael Manager are documented in this file.
Format based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/).

## Features

**Monitor** - CPU frequency (Little and Big cluster), GPU, RAM, battery, governor, ZRAM, temperature, CPU / GPU / kernel info, terminal log.

**Tools** - CPU governor and max frequency, ZRAM size and compression algorithm, thermal control, GPU frequency control, IO scheduler, clean cache, screen saturation boost, graphics renderer, disable CPU vsync, keybox generator.

**Settings** - glass style, icon color theme, background color.

## [Unreleased]

### Fixed
- Editor Video: export akhirnya bisa jalan. Penyebabnya ketemu dari screenshot error user: `NoClassDefFoundError: com/arthenica/smartexception/java/Exceptions` — POM fork ffmpeg-kit tidak mendeklarasikan dependensinya, sehingga kelas itu tidak ikut ter-package. Ditambahkan eksplisit `com.arthenica:smart-exception-java:0.2.1` di build.gradle. Semua fitur edit (trim/split/merge/speed/filter) ikut jalan karena semuanya lewat export FFmpeg.
- Editor Video: export tidak lagi force-close. Perintah FFmpeg kini dikirim sebagai array argumen (tanpa parsing string yang rawan salah kutip), pemanggilan FFmpeg dibungkus try/catch sehingga kalau library native gagal dimuat aplikasi tetap hidup dan menampilkan penyebabnya, dan kalau export gagal karena video-nya, pesan error FFmpeg terakhir ikut ditampilkan di layar.
- Editor Video: preview video tidak lagi force-close saat diputar. Pemutar diganti dari VideoView ke ExoPlayer (sudah dipakai aplikasi untuk pemutar YouTube) — kalau ada video yang tidak bisa diputar, muncul pesan error, aplikasi tetap jalan.

### Added
- Editor Video (Phase 1, ala CapCut): potong (trim), bagi (split), gabung (merge), kecepatan 0.5x–2x, dan filter warna (Normal, Hangat, Dingin, Hitam-Putih, Vivid). Hasil tersimpan di Movies/ArkaelManager. Render memakai FFmpeg (ffmpeg-kit).

## [3.0] - 2026-10-20

### Changed
- Automatic releases: every push builds, signs, tags and publishes a new version
- In-app update checker (shows a dialog when a newer release is available)
- UI v4.2: animated banner rings, removed "Change Banner"
- UI v4 / v3 / v2: new layout, animated gauges, fading banner edge
- New Arkael Manager banner, app icon and chip-style icon
- Modern theme and fonts (Poppins, navy/orange), vector icons, glass cards
- Auto-sized battery text, restored tools icon
- Removed passkey and kernel check; app is always unlocked
- Renamed app and package to Arkael Manager (com.arkael.app)
- Licensed under GPL-3.0

