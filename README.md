# 🧸📚 Perpustakaan Cerita Anak (Android APK)

Aplikasi Android ramah anak untuk membaca dan mendengarkan koleksi buku cerita PDF dari Google Drive tanpa login, lengkap dengan **penyimpanan offline otomatis** (cerita yang sudah dibuka / sedang dibaca langsung tersimpan di memori HP sehingga terbuka instan tanpa internet!).

## Fitur Utama
- **Offline Otomatis & Super Cepat:** Setiap buku yang dibuka (termasuk semua buku di tab *Sedang Dibaca*) otomatis disimpan di memori internal perangkat + cache katalog & sampul + PDF.js dibundel offline.
- **UI Ceria Khusus Anak:** Warna hangat ramah anak, tombol bulat besar, badge `⚡ Offline`, tab khusus `⚡ Offline`, dan Mode Malam (dongeng sebelum tidur).
- **Flipbook Interaktif:** Efek balik halaman 3D (1 halaman di HP, 2 halaman di tablet/landscape), swipe, zoom, tema baca (Normal/Sepia/Malam), bookmark halaman, dan fallback Google Drive Viewer.
- **Audiobook Native Android (TTS):** Membacakan cerita otomatis dalam Bahasa Indonesia & Inggris menggunakan mesin Text-to-Speech bawaan Android (tetap jalan saat offline!).

## Cara Build APK Otomatis via GitHub Actions
1. Perbarui kode Google Apps Script Anda dengan isi file `apps-script/Code.gs`, lalu **Deploy > New deployment > Web app** (akses: **Anyone / Siapa saja**). Salin URL `/exec`.
2. Upload seluruh isi folder ini ke repository GitHub baru (misalnya `perpustakaan-cerita-anak-android`).
3. Di GitHub, buka **Settings > Secrets and variables > Actions > Variables > New repository variable**:
   - Name: `APPS_SCRIPT_URL`
   - Value: URL `/exec` dari langkah 1.
4. Buka tab **Actions > Build APK Perpustakaan Cerita Anak > Run workflow**.
5. Setelah selesai (~2 menit), unduh file `Perpustakaan-Cerita-Anak-APK` dari bagian **Artifacts**, ekstrak, lalu instal `Perpustakaan-Cerita-Anak.apk` di HP Android!
