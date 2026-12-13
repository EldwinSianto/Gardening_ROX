# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Apa ini

Bot **full-auto 24/7** Ragnarok X (`com.play.rosea`) berbentuk **AccessibilityService** Android. Bot memotret layar game, membaca statusnya via ONNX OCR + template matching, lalu men-tap lewat root atau gesture accessibility. Menyelesaikan captcha matematika sendiri.

Awalnya hanya gardening; sekarang gardening adalah salah satu fase. Fase lainnya: bakar Odin ke monster (mengisi stamina), Mission Board harian, Guild Orders, dan hunt monster sebagai pengisi jeda. `BotOrchestrator` yang memilih fase berikutnya.

Komentar kode ditulis dalam bahasa Indonesia — ikuti gaya itu. Komentar di sini padat menjelaskan **kenapa** sebuah nilai/urutan dipilih (biasanya hasil debugging live di device). Jangan hapus komentar semacam itu saat refactor; itu satu-satunya catatan hasil eksperimen.

## Build

Tidak ada `local.properties`; SDK diambil dari env `ANDROID_HOME`, dan build butuh JDK 17 lewat `JAVA_HOME`. Kalau keduanya belum di-set global, isi dulu di shell yang sama. Pakai wrapper proyek (Gradle 8.0); path di bawah hanya contoh, sesuaikan dengan PC-nya:

```powershell
$env:ANDROID_HOME = 'C:\Android'
$env:JAVA_HOME = 'C:\Java\jdk-17.0.20.1+1'
.\gradlew.bat :app:assembleDebug --no-daemon
```

APK keluar di `app/build/outputs/apk/debug/app-debug.apk`.

- `settings.gradle` hanya `include ':app'` — direktori `OcrLibrary/` **tidak ikut ter-build**. Itu kode referensi RapidOCR (pakai OpenCV + JNI), bukan dependensi. Implementasi OCR yang benar-benar dipakai ada di `app/src/main/java/com/roxgarden/ocr/`, murni Kotlin + onnxruntime-android.

## Unit test

```powershell
.\gradlew.bat :app:testDebugUnitTest --no-daemon
```

Test JUnit di `app/src/test/java/com/roxgarden/` berjalan di JVM tanpa device. Cakupannya hanya **logika murni**: keputusan orchestrator, identifikasi layar dan jalur keluar `UiScreenGraph`, parsing teks, pencocokan ikon tanaman, dan kelengkapan katalog. Capture, OCR, gesture, dan timing tidak tercakup; itu tetap harus diverifikasi di device.

`unitTests.returnDefaultValues = true` membuat panggilan Android (`Log`, `Bitmap`) di test mengembalikan 0/null tanpa error, jadi test yang menyentuh `Bitmap` bisa lolos tanpa menguji apa pun. Karena itu, pisahkan logika baru dari `Bitmap`/`Context` sebagai fungsi `internal` di `companion object` (contoh: `GuildOrderRunner.selectNextCandidate`, `CityNavigator.chooseScrollDirection`).

## Testing di device

Target utama adalah **cloud phone (Redfinger) tanpa akses adb**, jadi alat debugnya on-device, di `MainActivity`:

- **🔍 DIAGNOSA** — `GardenService.runDiagnostics()`, menampilkan state service dalam dialog.
- **👁 HUD STATUS** — panel live langkah bot + penanda titik tap.
- **🔲 KOTAK REGION (LIVE)** — kotak di area yang sedang dianalisis. Dilepas dari layar sesaat tiap capture supaya tidak ikut terpotret.
- **🫧 POPUP MELAYANG** — [FloatingControlManager.kt](app/src/main/java/com/roxgarden/FloatingControlManager.kt): bubble di atas game untuk Start/Stop, jalankan Daily/Guild manual, ganti mode, dan toggle overlay.

[TapTracker.kt](app/src/main/java/com/roxgarden/TapTracker.kt) mencatat tiap tap (pemanggil, zona UI, teks HUD saat itu, jalur root/a11y) ke logcat `TapTrack`, `tap_log.txt` di external files dir, dan dialog DIAGNOSA. Ini titik awal untuk melacak salah-klik, jadi **selalu isi argumen `source`** di `performTap`. [PerfStats.kt](app/src/main/java/com/roxgarden/PerfStats.kt) mencatat durasi tiap langkah (EMA).

Kalau adb tersedia (MuMu lokal), ada broadcast receiver khusus test yang di-register di `onServiceConnected`:

```bash
adb shell am broadcast -a com.roxgarden.SCAN_WEATHER   # paksa scan cuaca + navigasi
adb shell am broadcast -a com.roxgarden.NAV_BOOST --es plant cactus --es city Morroc
adb shell am broadcast -a com.roxgarden.PANEL_TEST     # tes buka panel Life
adb shell am broadcast -a com.roxgarden.STUCK_TEST     # picu watchdog tanpa nunggu 5 menit
adb shell am broadcast -a com.roxgarden.BURN_ODIN      # bakar Odin ke monster
adb shell am broadcast -a com.roxgarden.DAILY_MISSION --ei max 1 --ez skipnav true  # skipnav = langsung ke loop misi
adb shell am broadcast -a com.roxgarden.RUN_GUILD_ORDER --ei max 1                  # BISA membelanjakan Zeny
```

## Arsitektur

### GardenService — hub tunggal

[GardenService.kt](app/src/main/java/com/roxgarden/GardenService.kt) (~4200 baris) memegang capture, OCR, gesture, loop gardening, captcha, dan peluncuran tiap fase. Semua komponen lain menerima kemampuan itu **lewat lambda**, tidak pernah mereferensikan service balik.

Loop gardening (`gardenLoop`) adalah `Runnable` yang me-`postDelayed` dirinya sendiri di main Handler — bukan coroutine loop. Kerja berat (capture + OCR) dilempar ke `scope` (Dispatchers.IO), hasilnya di-`handler.post` balik. Tiga flag menjaga agar tidak ada dua alur jalan bersamaan: `ocrInProgress`, `isHandlingCaptcha`, `gardenPaused`.

### BotOrchestrator — pemilih fase

[BotOrchestrator.kt](app/src/main/java/com/roxgarden/BotOrchestrator.kt) `decide()` membaca kondisi nyata (Odin & stamina dari HUD/Profil, status tugas dari Carnival) lalu mengembalikan satu `BotDecision`. `launchOrchestratorDecide()` di GardenService yang mengeksekusinya. Urutan prioritas:

1. **BurnOdin** — ada Odin dan stamina belum penuh.
2. **Gardening** — Odin ≥ `odinHighThreshold` (8400). Daily ditunda karena hadiahnya (sampai 1600) akan meluap melewati kapasitas 10.000.
3. **GuildOrders**, lalu **DailyMission** — kalau Carnival menunjukkan belum selesai.
4. **Gardening** biasa, atau **HuntMonster** kalau di luar window G1/G2 (jeda ≥ 3 menit) atau stamina dan Odin habis.
5. **HuntMonster** — kalau gardening dimatikan.

Kalau hunt juga mati atau sedang cooldown, hasilnya **IdleWait** (cek lagi 2 menit kemudian).

Pada prioritas 2 juga berlaku hunt sela di luar window. Evaluasi ulang terjadi saat START, setiap fase selesai, stamina habis, karakter mati, dan reset harian. Hari bot berganti pukul **05:05** (`BotConfig.dailyResetKey`), bukan 00:00, memberi jeda 5 menit setelah reset server 05:00.

**Kontrak pause/resume — wajib untuk setiap fase.** `gardenLoop` langsung return saat `gardenPaused` tanpa menjadwalkan ulang dirinya. Jadi siapa pun yang mem-pause wajib, di `finally`, mengembalikan `gardenPaused = false` lalu melanjutkan (`launchOrchestratorDecide` atau re-post loop). Kalau terlewat, bot mati diam-diam tanpa error. Aturan terkait:

- Job baru harus didaftarkan di `cancelAllActiveWork()`, supaya tidak ada dua fitur yang berebut tap.
- Callback tertunda untuk gardening harus membandingkan `gen` dengan `loopGeneration`; hasil dari generasi lama dibuang.
- Fase yang gagal diberi cooldown (Odin/hunt 2 menit, Daily 30 menit, Guild 60 menit) supaya orchestrator tidak mengulangnya terus.
- Panggil `markGardenActivity()` selama fase panjang, supaya watchdog tidak menyala.
- Jangan jalankan `gardenLoop` kalau navigasi ke kebun gagal; karakter masih di map monster.

### BotConfig — pengaturan

[BotConfig.kt](app/src/main/java/com/roxgarden/BotConfig.kt) adalah satu sumber pengaturan untuk UI, popup, dan service (SharedPreferences `roxgarden_prefs`, key `fa_*`), termasuk penanda "selesai hari ini". `enableCoc` (Chamber of Commerce) baru placeholder: belum ada runner yang memakainya.

### Ruang koordinat kanonik 720p — invarian paling penting

Semua template dicrop di 1280×720 dan dicocokkan piksel 1:1 (SSD/SAD). Di resolusi lain match **gagal total**, bukan meleset sedikit. Karena itu:

- `toCanonical()` men-scale tiap capture ke tinggi 720; `screenWidth/screenHeight` = dimensi kanonik.
- Semua analisis (template, OCR, region, captcha) bekerja di ruang kanonik.
- `performTap`/`performSwipe` memetakan balik ke resolusi asli lewat `toRealX/toRealY`.

Kode baru yang menyentuh koordinat harus tetap di ruang kanonik sampai titik tap.

### Jalur tap

`performTap`/`performSwipe` mencoba root dulu: [RootTouchInjector.kt](app/src/main/java/com/roxgarden/RootTouchInjector.kt) menulis langsung ke `/dev/input/eventX`, hanya kalau ada root **dan** game di display 0. Selain itu memakai `dispatchGesture`. Alasannya: di MuMu 12, gesture accessibility berbagi `DeviceId(-1)` dengan keymap, sehingga pointer bisa nyangkut dan semua tap ditolak diam-diam. Shell root untuk tap sengaja terpisah dari shell `screencap`.

### Capture berjenjang

`captureScreen()` mencoba beberapa jalur karena tiap host emulator beda perilaku: root `screencap -d <physId>` (MuMu multi-tab, display privat) → `takeScreenshot(displayId)` → MediaProjection. `hasRoot()` dicache sekali; tanpa itu device non-root memanggil `su` tiap iterasi.

`refreshGameDisplay()` mencari display yang menampilkan `GAME_PACKAGE` — tab MuMu adalah display terpisah, jadi id-nya tidak boleh diasumsikan 0.

### Disiplin bitmap

Tiap iterasi membuat bitmap ~3.7MB. Pernah menyebabkan OOM/lowmemorykill, jadi kepemilikan bitmap eksplisit: cabang yang butuh piksel (`CAPTCHA_PRESENT`, `GARDENING_READY`) memegang `img`, sisanya `recycle()` segera setelah dimensi disalin. Saat menambah cabang status baru, tentukan pemiliknya.

### Kalibrasi region

[DebugOverlayManager.kt](app/src/main/java/com/roxgarden/DebugOverlayManager.kt) menyimpan region sebagai **fraksi layar** (`x1f/y1f/x2f/y2f`), bisa digeser lewat overlay dan auto-save ke SharedPreferences `roxgarden_regions`. Default di kode adalah hasil kalibrasi live — makanya angkanya panjang. Kode membaca region via `regionPx(id, bitmap)`; kalau region belum dikalibrasi, sebagian jalur fallback ke konstanta (`GARDENING_BTN_X/Y`).

### UiScreenGraph — mengenali layar dan jalan keluar

[UiScreenGraph.kt](app/src/main/java/com/roxgarden/UiScreenGraph.kt) memetakan tiap panel game ke `ScreenNode` (penanda teks, prioritas, edge keluar). `CityNavigator.closePanels()` memakainya untuk mencari jalur terpendek (BFS) kembali ke `HUD_MAIN`. Panel baru ditambahkan di sini (`ScreenId` + `ScreenNode`, plus kasus di `UiScreenGraphTest`), bukan dengan `if` baru di tiap fitur.

- **Jangan menekan Back buta.** Di layar polos, Back memunculkan dialog keluar game. Tekan hanya kalau panel terbukti terbuka.
- Penanda harus frasa khas panel, bukan label ikon HUD.
- Teks di pita chat (y > 0.78) dikecualikan karena isinya bebas dari pemain lain.

### Fitur terpisah (sengaja bisa dibuang)

[WeatherScanner.kt](app/src/main/java/com/roxgarden/WeatherScanner.kt) (baca forecast cuaca per kota lewat world map) dan [CityNavigator.kt](app/src/main/java/com/roxgarden/CityNavigator.kt) (pindah kota lewat Life → Gardening → Encyclopedia) dikonstruksi murni dari lambda. Blok pemanggilnya di GardenService ditandai komentar `WEATHER SCAN` / `CITY NAV`. Pertahankan properti ini — hapus file + blok bertanda = fitur hilang bersih.

Fitur berikut memakai pola konstruksi lambda yang sama. Sekarang orchestrator juga memanggilnya, jadi membuangnya berarti ikut menghapus cabang keputusannya:

- [OdinManager.kt](app/src/main/java/com/roxgarden/OdinManager.kt) — baca Odin/stamina, `burnOdin()`, dan `huntMonsters()` lewat Recommended Training Points.
- [CarnivalScanner.kt](app/src/main/java/com/roxgarden/CarnivalScanner.kt) — baca status tugas harian dari panel Carnival. Hasilnya dicache; panggil `invalidateCache()` setelah mengerjakan tugas.
- [DailyMissionRunner.kt](app/src/main/java/com/roxgarden/DailyMissionRunner.kt) — Mission Board. Bot tidak punya logika combat; ia mengandalkan auto-travel dan auto-battle game. Desain awal (2026-08-26) ada di `docs/superpowers/`; kode sudah berkembang dari situ.
- [GuildOrderRunner.kt](app/src/main/java/com/roxgarden/GuildOrderRunner.kt) — submit Guild Orders, mendahulukan item yang sudah dimiliki. **Bisa membelanjakan Zeny dan aktif secara default** (`guildOrderBuyZeny`), maksimal `guildOrderMaxZeny` (500.000) **per order**. Jangan longgarkan pagar pembeliannya: ikon koin harus terbukti emas (bukan mata uang premium) dan harga harus terbaca serta di bawah batas.

[GardenPlanner.kt](app/src/main/java/com/roxgarden/GardenPlanner.kt) memilih pasangan (tanaman, kota) pertama yang cuacanya **sedang** boost, menurut prioritas user. Pakai `WeatherScanner.currentSlots`, bukan slot pertama hasil scan — slot basi setelah 20 menit. `chooseOrFallback` dipakai saat karakter harus kembali ke kebun walau tidak ada boost: pilih boost terdekat berikutnya, lalu tanaman prioritas #1.

### OCR

[ModelManager.kt](app/src/main/java/com/roxgarden/ocr/ModelManager.kt) memilih model berjenjang:

1. `assets/ocr_english/` (det+rec+cls+dict, bundled) — dipakai kalau keempat file ada.
2. PP-OCRv5 di-download dari `models.ente.io` dengan verifikasi SHA-256.
3. `assets/ocr_captcha/` — rec model **khusus captcha** hasil training sendiri (digit + `+ - *`); det & cls di-reuse dari model utama.

Pembagian peran: **OCR membaca state, template matching mengkonfirmasi**. Ada fast-path yang mengganti OCR (~1-2s) dengan template orb (~30ms) saat tombol hampir pasti siap; `fastPathStreak` membatasi rantai tanpa-OCR supaya salah tebak selalu terkoreksi.

### HUD self-capture

Bot memotret layarnya sendiri, jadi `maskHud()` menghitamkan area panel HUD dan popup melayang (`maskRectFrac()`) di tiap frame. Tanpa itu teks HUD ("navigasi Morroc") bisa match fuzzy dan bot men-tap HUD-nya sendiri. Batas mask (`BotHud.MASK_X/MASK_Y`) **harus** sinkron dengan posisi panel.

### Watchdog & mode waktu

- Karakter bisa nyangkut di tengah map dengan kota yang benar — navigasi biasa mengira "sudah sampai". `GARDEN_STUCK_MS` (5 menit tanpa aktivitas kebun) memicu `recoverStuckNavigation()`.
- Mode G1/G2 (`shouldGardenNow`, `isG1Window`): G1 = jam genap menit :01–:39. Pergantian di menit :40 — batas ini pernah salah (`1..40`) dan telat satu menit.

## Menambah tanaman baru

1. Crop thumbnail encyclopedia → `app/src/main/assets/plants/<id>.png`
2. Tambah satu `PlantDef` di `PlantCatalog.ALL`, **di posisi yang sesuai urutan encyclopedia**. `gridIndex` harus urut dari 0 tanpa celah (geser tanaman sesudahnya) dan `gatherLevel` tidak boleh turun; keduanya dipakai untuk menentukan arah scroll. `displayName` harus sama dengan nama di game karena dipakai memverifikasi pilihan.
3. Setiap kota tanaman wajib ada di `PlantCatalog.CITY_ORDER`; kalau belum, test gagal. Sisipkan menurut urutan utara→selatan: scan mengikuti urutan ini dan sweep mencari ke selatan dulu, jadi urutan yang benar membuat sweep pendek. Tiga kota utama (Glast Heim, Sograt Desert, Morroc) sengaja tetap di depan. Namanya harus sama dengan label di world map, karena kota dicari lewat OCR label itu.
4. Perbarui jumlah tanaman (sekarang 105) di `PlantCatalogTest`, lalu jalankan unit test.

Ikon kota di `WeatherScanner.CITY_ASSETS` opsional; sekarang hanya Glast Heim, Sograt Desert, dan Morroc yang memakainya. Kota yang terdaftar di sana dicari **hanya** lewat template, tanpa fallback OCR, jadi crop yang buruk lebih merugikan daripada tidak ada ikon. Key-nya harus sama persis dengan nama di `PlantDef.cities`.

## Training model captcha

`captcha_train/` berisi pipeline PaddleOCR (fine-tune `en_PP-OCRv4_rec` → SVTR_LCNet, 13 karakter, val 100%):

- `prep_dataset.py` — split train/val stratified per operator, generate `rec_gt_*.txt` + `captcha_dict.txt`
- `captcha_rec.yml` — config training (path absolut `c:/RoxGarden/...`; dataset mentah di `c:/captcha_data/16384/`)
- `eval_infer.py` — hitung akurasi dari `infer.log`
- `verify_onnx.py` — verifikasi ONNX hasil export dengan CTC decode manual

Hasilnya (`rec.onnx` + `dict.txt`) di-copy ke `app/src/main/assets/ocr_captcha/` dan versinya dinaikkan lewat `CAPTCHA_VERSION` di ModelManager agar cache di device ter-refresh.

## Catatan encoding

Sebagian komentar di `GardenService.kt` mengandung mojibake dari penyimpanan encoding campuran (`â"€â"€` untuk garis pemisah, `â€"` untuk em-dash). Jangan perbaiki massal — hasilnya diff besar tanpa nilai. Tulis file baru sebagai UTF-8 dan cukup benahi baris yang memang sedang kamu sentuh.
