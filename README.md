# Mini Kamera MP4 Dönüştürücü (`MiniKameraMP4Fixer`)

**Türkçe** · [English](README.en.md)

**v1.2.0** · Mini / retro kameraların **.avi** (MJPEG/XviD + PCM/ADPCM) videolarını kalite, grain dokusu, EXIF/GPS ve tarih bilgilerini koruyarak her yerde açılan **MP4 (H.264 + AAC)** biçimine çeviren taşınabilir Windows uygulaması (TR) ve çevrimdışı Android uygulaması (TR/EN).

> **Sorun:** Retro kameraların full-range (`yuvj420p`) `.avi` videoları Google Fotoğraflar, tarayıcılar ve Windows Medya Oynatıcı'da siyah ekran verir veya yüklenmez. Bu araç kırpma/ölçekleme yapmadan standart `H.264 + yuv420p (TV) + AAC` MP4 üretir.

## Öne çıkan özellikler

- **Taşınabilir & yöneticisiz kurulum:** Tek dosya `MiniKameraMP4Fixer.exe` (Python gerekmez). Eksik FFmpeg, FFprobe ve ExifTool tek tıkla yanındaki `tools\` klasörüne kurulur (yazma izni yoksa `%LOCALAPPDATA%\MiniKameraMP4Fixer\tools\`). Kurulum sonrası internet gerekmez; `tools\` ile USB'de taşınabilir.
- **GPU hızlandırma + CPU fallback:** NVIDIA **NVENC**, AMD **AMF**, Intel **QSV** otomatik denenir; hata olursa yarım dosya silinip tek sefer **libx264 (CPU)** ile yeniden denenir.
- **Renk, kırpmasız çıktı ve akıcı sarma:** `pc` / `yuvj*` → `yuv420p` (`color_range tv`, `≥720p` `bt709` / `<720p` `smpte170m`), tek boyutlarda 1 px siyah `pad`, 1 sn keyframe (`-g`) ve `-avoid_negative_ts make_zero`.
- **Akıllı tarih ve Google Fotoğraflar saat düzeltmesi:** `smart` (varsayılan) sahte fabrika tarihlerini (`2010:06:29`, `<2018`) atlayıp dosya tarihini alır ve eski `date` sızıntısını önler. Varsayılan açık `+faststart+use_metadata_tags` ile UTC `creation_time` ve yerel ofsetli (`+03:00` vb.) etiketler yazılır (`artist`, `copyright`, `ISRC` korunur). Kapatılırsa `+faststart` klasik MP4 atomu üretir.
- **Metadata & güvenlik:** ExifTool ile EXIF/GPS/kamera bilgileri MP4'e aktarılıp doğrulanır; Windows dosya tarihleri Win32 `SetFileTime` ile kopyalanır. Orijinale dokunulmaz (`.tmp.mp4` + atomik taşıma).
- **İsteğe bağlı ses düzeltme:** Mini kameraların hışırtılı, uğultulu ve kısık sesi için **Kapalı** (varsayılan) / **Hafif** / **Güçlü** seçenekleri; Windows'ta videonun 10 saniyesini **Orijinal** ve **Düzeltilmiş** olarak dönüştürmeden önce dinleyebilirsiniz ([ayrıntılar](#ses-düzeltme)).
- **Ek araçlar:** İsteğe bağlı döndürme (`0/90/180/270°`), hatırlanan ayarlar, kuyruk sonu aksiyonu (ses / klasör / uyku / kapatma), sürükle-bırak arayüz ve **Teknik & EXIF İncele** ekranı.

## Dönüştürme modları

| Mod | Özet | GPU |
| --- | --- | --- |
| **Retro — Aslına En Yakın** *(varsayılan)* | Her yerde açılır, kumlanmayı korur (`libx264` CRF 13, `fast`, `-tune grain`, High, `yuv420p`, `tv`); dosya ~2 kat | Hayır |
| **Hızlı Retro — Aslına Çok Yakın** | Her yerde açılır, birkaç kat hızlı: NVENC/AMF/QSV (qp 14); GPU yoksa `libx264` CRF 14 | Evet |
| **Kayıpsız Arşiv — Her Piksel Aynı** | Görüntü bit düzeyinde aynı (`libx264` CRF 0); dosya ~6 kat, Google Fotoğraflar ve bazı oynatıcılar açmayabilir | Hayır |

> Zaten uyumlu H.264 olan videolar üç modda da yeniden kodlanmadan kopyalanır.

*Ses:* AAC (Windows'ta MP3 de) kopyalanır; diğerleri AAC'ye çevrilir (mono 128k, stereo+ 192k; 32000/44100/48000 Hz korunur, diğerleri 44100 Hz).

## Ses düzeltme

| Seçenek | Ne yapar | Ne zaman |
| --- | --- | --- |
| **Kapalı** *(varsayılan)* | Sese dokunmaz | Ses zaten iyiyse |
| **Hafif** | Takırtıları siler, uğultu ve hışırtıyı hafifçe azaltır, ses yüksekliğini dengeler (`highpass` + `afftdn` + `loudnorm`) | Doğal ortam sesi önemliyse |
| **Güçlü** | Takırtı ve tıkları siler, gürültüyü güçlü temizler, konuşmayı öne çıkarır (`adeclick` + `highpass` + `afftdn` + `equalizer` + `loudnorm`) | Konuşma hışırtıya karışıyorsa; müzik ve ortam sesi zayıflayabilir |

Her videonun gürültüsü önce 11 frekans bandında ölçülür ve temizleme ona göre ayarlanır. Kameraya dokunma takırtıları tek tek bulunur ve yalnızca o birkaç milisaniye kısılır. Düzeltme açıkken AAC ses de yeniden kodlanır. Sessiz videolarda uygulanmaz.

## Hızlı kullanım (Windows)

1. GitHub **Releases**'tan `MiniKameraMP4Fixer.exe` dosyasını çalıştırın; eksik araç varsa **Otomatik Kur**'a tıklayın.
2. Videoları/klasörleri sürükleyip bırakın (varsayılan `.avi`; isteğe bağlı diğer video uzantıları) ve **Başlat**'a basın.
3. Çıktılar kaynak içindeki `MP4_Duzeltildi\` klasörüne yazılır (`.mp4` kaynaklar `<ad>_duzeltilmis.mp4` olur; `a.avi` ve `a.mov` gibi aynı adlı kaynaklar `a.mp4` ve `a_mov.mp4` olarak ayrılır). Karttaki **İncele** ile kaynak/çıktıyı yan yana karşılaştırın.

## Android sürümü (`android/`)

Kotlin + Jetpack Compose (Material 3, `minSdk 26`, `com.albus.minicameramp4fixer`) ile aynı 3 modu ve renk/tarih mantığını çevrimdışı çalıştırır (TR/EN arayüz, Releases'tan APK kurulur):

- **Dönüşüm & metadata:** GPU modunda `h264_mediacodec` (+ tek sefer `libx264` fallback). ExifTool yerine FFprobe + Kotlin RIFF/AVI okuyucu kullanılır.
- **Kameradan Aktar:** USB kabloyla takılan kamerayı listeler, `DCIM` klasörünü bulup onay ister, tüm video ve fotoğrafları telefonda seçilen klasöre kopyalar ve SHA-256 ile doğrular. İsteğe bağlı: videoları kuyruğa alma, hemen dönüştürme, hepsi doğrulandıktan sonra kameradan silme (varsayılan kapalı) ve sistemin güvenli çıkarma sayfasını açma.
- **Pratik özellikler:** `Kuyruk / Ayarlar / Günlük` sekmeleri, `Movies/MiniKameraMP4/` veya SAF/SD kart çıktı klasörü, Galeriden Paylaş, `± saat` / manuel tarih, FFmpeg komut önizleme + 5 sn test, sıralı adlandırma (`_1`, `_2`...), foreground service (API 35 `onTimeout`) ve isteğe bağlı doğrulama sonrası orijinali silme.
- **Derleme:** `android/` klasörünü Android Studio'da açın, [ffmpegkit-maintained/ffmpeg](https://github.com/ffmpegkit-maintained/ffmpeg) `full-gpl` `.aar` dosyasını (`arm64-v8a` + `x86_64`) `android/app/libs/` içine koyun, Sync edin (`smart-exception-java:0.2.1` Maven Central'dan gelir) ve APK derleyin. AAR yoksa uygulama çökmez, motor devre dışı kalır.

## Kaynaktan çalıştırma ve derleme (Windows)

```powershell
python -m pip install -r requirements.txt
python generate_icon.py
python main.py
```

Test ve EXE derleme:

```powershell
python -m compileall -q core ui main.py tests
python tests\test_command.py
.\build_exe.bat   # -> dist\MiniKameraMP4Fixer.exe
```

## Sorun giderme

| Belirti | Çözüm |
| --- | --- |
| SmartScreen uyarısı | İmzasız EXE için normaldir: **Daha fazla bilgi → Yine de çalıştır** |
| Araçlar eksik / indirme engelli | Rozete tıklayıp kurun veya `ffmpeg.exe`/`ffprobe.exe` → `tools\ffmpeg\`, `exiftool.exe` + `exiftool_files\` → `tools\exiftool\` ([FFmpeg](https://www.gyan.dev/ffmpeg/builds/), [ExifTool](https://exiftool.org)) |
| Tarih kayıyor / 2010 görünüyor | Tarih kaynağı **Akıllı** olsun, doğru saat dilimini seçin ve TZ düzeltmesini açık tutun |
| Yavaş dönüşüm / büyük dosya | **Hızlı Retro (GPU)** moduna geçin |

## Lisans

Kaynak kodu **MIT** lisanslıdır ([LICENSE](LICENSE)). `libx264` içeren `ffmpeg-kit-full-gpl` gömülü hazır Android APK'lar **GPL-3.0** bileşeni içerir; dağıtırken GPL-3.0 yükümlülükleri geçerlidir.