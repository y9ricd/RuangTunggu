# Dokumentasi Database & Source Code — RuangTunggu

## 1. Informasi Firebase Project
- **Project ID**: `ruangtunggu-289e0`
- **Database**: Cloud Firestore (`(default)`)
- **Authentication**: Firebase Authentication (Email/Password)

## 2. Struktur Koleksi Cloud Firestore
- `hospitals/{hospitalId}`: Data rumah sakit (nama, alamat, rating, jarak, jam buka, `available_poli`, `bpjs_accepted`, `facilities`).
- `poli/{poliId}`: Daftar poli (`name`, `short_name`, `start_hour`, `avg_consult_minutes`). Jumlah dokter dihitung dinamis dari koleksi `doctors`.
- `doctors/{doctorId}`: Daftar dokter per poli (`name`, `initials`, `specialty`, `poli_short_name`, `rating`, `experience_years`).
- `patients/{uid}`: Profil pasien (`id`, `full_name`, `nik`, `phone`, `email`, `auth_email`, `gender`, `birth_place_date`, `is_verified`).
  - `patients/{uid}/queues/{queueId}`: Data antrean aktif & riwayat pasien (terintegrasi real-time dengan Web Admin `RuangTunggu-Admin` via `collectionGroup("queues")`).
  - `patients/{uid}/notifications/{notifId}`: Notifikasi pasien.
  - `patients/{uid}/chat_messages/{msgId}`: Pesan chat dengan petugas loket RS.
  - `patients/{uid}/reminders/{remId}`: Pengaturan pengingat pasien.
- `reviews/{reviewId}`: Ulasan konsultasi pasien.
- `metadata/master_seed`: Versi seeder dataset master (`version: 2`).

## 3. Isi Paket Pengumpulan
- `RuangTunggu_SourceCode.zip`: Source code lengkap aplikasi Android (Kotlin + Jetpack Compose + Hilt + Firebase SDK), bersih tanpa folder `build/` dan `.gradle/`.
- `firestore_export.json`: Hasil ekspor langsung seluruh isi database Cloud Firestore saat ini.
- `RuangTunggu-debug.apk`: File installer APK debug siap pasang di Android.
