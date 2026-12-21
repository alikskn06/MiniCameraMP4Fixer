# Mini Kamera MP4 Dönüştürücü

**Türkçe** · [English](README.en.md)

**v1.0.0** · Mini / retro kameralarla çekilen **.avi** videoları her yerde açılan **MP4 (H.264 + AAC)** biçimine çeviren, tamamen Türkçe arayüzlü, taşınabilir (portable) masaüstü uygulaması.

## Sorun / Çözüm

Mini ve retro kameralar videolarını genellikle **MJPEG (`yuvj420p`, full-range)** veya **XviD/DivX** video + **PCM/ADPCM** ses içeren `.avi` kapsayıcısında kaydeder. Bu videolar Google Fotoğraflar'da, web tarayıcılarında ve Windows Medya Oynatıcı'da yüklenirken **ses gelir ama görüntü siyah kalır**, ya da hiç yüklenmez. Sebep video codec'i / kapsayıcı uyumsuzluğu ve full-range renk aralığıdır.

Bu program videoyu **kırpmadan, ölçeklemeden ve kaliteyi bozmadan** standart MP4'e (H.264 High profile + `yuv420p` + TV renk aralığı + AAC ses) dönüştürür; **EXIF / GPS / tarih / kamera bilgilerini** ve **Windows dosya tarihlerini** korur.

---

## Özellikler

- **Taşınabilir EXE:** `MiniKameraMP4Fixer.exe` tek dosyadır; Python kurulumu gerekmez.
- **Otomatik `tools\` algılama ve yöneticisiz kurulum:** FFmpeg, FFprobe ve ExifTool uygulamanın yanındaki `tools\` klasöründen kullanılır; eksikse açılışta uyarı gelir ve tek tıkla indirilir. Kurulum **yönetici izni gerektirmez** (yazma izni yoksa `%LOCALAPPDATA%\MiniKameraMP4Fixer\tools\` kullanılır). Araçlar hazır olduğunda internet gerekmez.
- **GPU hızlandırma + otomatik CPU fallback:** NVIDIA **NVENC**, AMD **AMF** ve Intel **QSV** mini testle algılanır; yalnızca yeniden kodlama gereken modlarda kullanılır. GPU kodlayıcı bir dosyada hata verirse yarım `.tmp.mp4` silinir ve video **libx264 (CPU)** ile bir kez yeniden denenir.
- **Kırpma yok, kalite korunur:** Orijinal çözünürlük, en-boy oranı ve FPS korunur; yalnızca tek piksellik boyutlarda 1 piksellik siyah kenar (`pad`) eklenir.
- **Full-Range → TV dönüşümü:** `pc` / `yuvj*` kaynaklar kontrast bozulmadan `color_range tv` ile `yuv420p` çıktıya ölçeklenir.
- **Takılmasız ileri sarma:** Yeniden kodlanan tüm çıktılarda **1 saniyelik keyframe (`-g`)** ve `-avoid_negative_ts make_zero` kullanılır; Google Fotoğraflar'da ve oynatıcılarda ileri/geri sarma akıcı çalışır.
- **Tarih kaynağı seçimi:** `smart` / `file` / `embedded`.
  - `smart` (varsayılan): Gömülü tarih geçerliyse korunur; **sahte fabrika tarihi** (ör. `2010:06:29 00:00:00` veya yılı 2018'den eski) atlanır ve dosyanın oluşturma/değiştirme tarihi kullanılır.
  - `file`: Her zaman dosya tarihi kullanılır.
  - `embedded`: Her zaman gömülü metadata (EXIF / RIFF) kullanılır.
- **Google Fotoğraflar UTC / offset düzeltmesi:** `QuickTime:CreateDate / ModifyDate / MediaCreateDate / TrackCreateDate` tarihleri **UTC (+00:00)** olarak; `Keys:CreationDate` ve `XMP` tarihleri **açık yerel ofsetle** (`+03:00` gibi) yazılır; böylece Google Fotoğraflar'da tarih/saat kayması olmaz.
- **EXIF / GPS / kamera + dosya tarihleri:** ExifTool ile `Make`, `Model`, `Artist`, `Description`, GPS koordinatları ve tarih etiketleri MP4'e aktarılır, ardından **doğrulanır**. Windows oluşturma/değiştirme/erişim zamanları Win32 `SetFileTime` ile çıktıya birebir kopyalanır.
- **İsteğe bağlı döndürme:** 0° / 90° / 180° / 270°. Otomatik döndürme yapılmaz; açılı döndürme seçiliyse `smart` modda bile video yeniden kodlanır (kopyalama modunda uygulanamaz).
- **İsteğe bağlı hafif ses iyileştirme:** `highpass=f=80` + `loudnorm=I=-16:TP=-1.5:LRA=11` ile dip gürültüsü azaltılır ve ses dengelenir; örnekleme hızı standart bir değere (32000 / 44100 / 48000 Hz) sabitlenir. Sessiz videolarda filtre eklenmez (`-an`).
- **Kuyruk bitince isteğe bağlı aksiyon:** Bildirim sesi, çıktı klasörünü aç, uyku moduna al veya bilgisayarı kapat (60 sn geri sayım, iptal edilebilir). İşlem **Durdur** ile iptal edildiyse bu aksiyon **çalıştırılmaz**.
- **Sürükle-bırak + modern arayüz:** Koyu/açık tema, önizleme kareleri, teknik rozetler, canlı hız/ETA, işlem günlüğü, rapor penceresi ve **Teknik & EXIF Denetleyici** (kaynak ↔ çıktı karşılaştırması).
- **Orijinallere dokunmaz:** Kaynak dosyalar hiçbir zaman değiştirilmez. Çıktı önce `<ad>.tmp.mp4` olarak yazılır, FFprobe + EXIF ile doğrulanır, sonra atomik olarak taşınır.

### Seçenek anahtarları (sağ panel)

- GPU hızlandırma kullan (NVIDIA / AMD / Intel)
- Tüm EXIF / Konum / Tarih / Kamera verilerini aktar (ExifTool)
- Videoda tarih yoksa dosya tarihini metadata'ya yaz
- Google Fotoğraflar saat dilimi kaymasını önle (UTC + TZ)
- Windows dosya oluşturma/değiştirme tarihlerini koru
- Dönüşüm sonrası FFprobe & EXIF doğrulaması yap
- Çıktı MP4 zaten varsa atla
- Hafif ses iyileştirme (dip gürültüsü azalt + sesi dengele)

---

## Dönüştürme modları

| Mod | Ne yapar | GPU desteği |
| --- | --- | --- |
| **Birebir Retro — En Sadık Doku (-tune grain · CPU)** *(varsayılan)* | Retro kamera kumlanmasını / grain dokusunu en sadık korur: mjpeg → H.264 x264 `-tune grain`, CRF 15, preset slow, high profile, `yuv420p`, `color_range tv`; zaten H.264 + `yuv420p` + çift boyutluysa (`rotate == 0`) yeniden kodlamadan `-c:v copy` yapar | Hayır (yalnızca CPU / x264) |
| **Orijinal Doku — Hızlı (Yüksek Bitrate · GPU)** | Aynı dokuyu hızlı korur: NVENC `-preset p6 -rc vbr -cq 14 -b:v 0`, AMF `-rc cqp -qp_i/-qp_p/-qp_b 14`, QSV `-global_quality 14 -look_ahead 0`; GPU yoksa/kapalıysa libx264 CRF 14, preset slow, high profile, `yuv420p`, `color_range tv`; uygun H.264 kaynakta `-c:v copy` | Evet (NVENC / AMF / QSV; kopyalamada devre dışı) |
| **Akıllı Mod (Önerilen)** | Video zaten H.264 + `yuv420p` + çift boyutluysa hiç yeniden kodlamadan `-c:v copy` yapar (%0 kayıp); değilse CRF 16 / preset slow / high profile / `yuv420p` / `color_range tv` ile üretir | Yeniden kodlamada evet (NVENC / AMF / QSV); kopyalamada devre dışı |
| **Maksimum Görsel Kalite** | Her zaman yeniden kodlar: libx264 CRF 14, preset slow, high profile, `yuv420p`, `color_range tv` | Evet |
| **Dengeli Boyut** | Her zaman yeniden kodlar: libx264 CRF 18, preset medium, high profile, `yuv420p`, `color_range tv` | Evet |
| **Matematiksel Kayıpsız (Arşiv)** | libx264 CRF 0, preset veryslow; piksel düzeyinde kayıpsız arşiv | Hayır (CPU / x264) |
| **Sadece Kapsayıcı Değiştir (-c copy)** | Video yeniden kodlanmadan MP4'e kopyalanır; ses AAC/MP3 ise kopyalanır, PCM/ADPCM ise AAC'ye çevrilir | Hayır (remux) |

Ortak ses kuralları: Ses zaten AAC ise `-c:a copy`; değilse AAC (mono 128k, stereo ve üstü 192k). Örnekleme oranı 32000 / 44100 / 48000 Hz ve ≥ 32000 ise korunur; değilse 44100 Hz'e yükseltilir.

> **Not:** Varsayılan mod **Birebir Retro — En Sadık Doku (-tune grain · CPU)**'dur; yalnızca CPU'da çalışır ve retro kumlanmayı en sadık korur. Daha hızlı dönüşüm ve daha makul dosya boyutu için **Orijinal Doku — Hızlı (GPU)** seçilebilir (ince kumlanmayı Birebir Retro kadar koruyamaz). MJPEG / XviD video akışları `-c copy` ile MP4'e kopyalandığında Google Fotoğraflar'da siyah kalabilir. Tam uyumluluk için **Birebir Retro** (varsayılan) kullanılmalıdır. CRF 0 kayıpsız H.264 çıktılarını Google Fotoğraflar ve bazı oynatıcılar açmayabilir.

---

## Hızlı kullanım

1. `MiniKameraMP4Fixer.exe` dosyasını çalıştırın (GitHub **Releases** sayfasından indirilebilir).
2. Araçlar (FFmpeg, FFprobe, ExifTool) eksikse açılışta uyarı gelir; **Otomatik Kur**'a tıklayın veya üst bardaki araç rozetine tıklayın. İndirme **yönetici izni gerektirmez**; araçlar EXE'nin yanındaki `tools\` klasörüne kurulur.
3. Videoları pencereye sürükleyip bırakın (veya **Video Seç** / **Klasör Seç** / **EXE'nin Bulunduğu Klasör**) ve **Başlat**'a basın.
4. Varsayılan çıktı: kaynak klasör içinde `MP4_Duzeltildi\` (alt klasör yapısı korunur). Kaynak zaten `.mp4` ise orijinali ezmemek için `<ad>_duzeltilmis.mp4` üretilir.
5. Kart üzerindeki **İncele** bağlantısı **Teknik & EXIF Denetleyici**'yi açar: kaynak ve çıktı yan yana karşılaştırılır (codec, çözünürlük, renk aralığı, süre, boyut, tarih, GPS, kamera).

> EXE üzerine bir dosya/klasör sürükleyip bırakırsanız uygulama doğrudan o öğelerle açılır. Varsayılan olarak yalnızca `.avi` taranır; **Diğer uzantıları dahil et** anahtarı `.mov, .mkv, .wmv, .mpg, .mpeg, .3gp, .flv, .mts, .m2ts, .dv, .mp4, .m4v, .ts, .webm` uzantılarını da ekler.

### İnternetsiz (USB) taşıma

`MiniKameraMP4Fixer.exe` ile yanındaki `tools\` klasörünü birlikte USB belleğe kopyalayın: başka bir bilgisayarda internet bağlantısı olmadan aynen çalışır.

---

## Kaynaktan çalıştırma

```powershell
python -m pip install -r requirements.txt
python generate_icon.py
python main.py
```

Testler:

```powershell
python -m compileall -q core ui main.py tests
python tests\test_command.py
```

`tests\test_command.py`, FFmpeg komut kurallarını (MJPEG + PCM + `yuvj420p` + tek piksel, sessiz video, H.264 kopya, tüm modlar) ve metadata / tarih / dosya zamanı yardımcılarını doğrular; hiçbir `-map_metadata` argümanında `?` karakteri olmadığını garanti eder.

## Yeniden derleme (`build_exe.bat`)

`build_exe.bat` şu adımları sırayla çalıştırır:

1. `python -m pip install -r requirements.txt`
2. `app_icon.ico` yoksa `python generate_icon.py` çalıştırılır (varsa yeniden üretilmez)
3. PyInstaller:

```powershell
python -m PyInstaller --noconfirm --clean --onefile --windowed --name "MiniKameraMP4Fixer" `
  --icon "app_icon.ico" --collect-all customtkinter --collect-all tkinterdnd2 `
  --add-data "app_icon.ico;." main.py
```

Çıktı: `dist\MiniKameraMP4Fixer.exe`

`requirements.txt`: `customtkinter`, `pillow`, `tkinterdnd2`, `pyinstaller`.

---

## Proje klasör yapısı

```text
main.py                  Giriş noktası (freeze_support + sys.argv ile sürükleme)
build_exe.bat            Bağımlılık + ikon + PyInstaller derlemesi
generate_icon.py         Pillow ile app_icon.ico üretimi
requirements.txt         customtkinter, pillow, tkinterdnd2, pyinstaller
core/
  media_engine.py        FFprobe analizi, FFmpeg komut üretimi, thumbnail, doğrulama, tarama
  metadata.py            ExifTool UTF-8 argfile, tarih önceliği, saat dilimi, doğrulama
  worker.py              Arka plan kuyruğu, iptal, paralel işlem, ETA/hız, .tmp.mp4 akışı
  file_times.py          Win32 SetFileTime ile Windows dosya tarihleri
  tools_manager.py       FFmpeg / FFprobe / ExifTool algılama, sağlık kontrolü, oto kurulum
ui/
  app.py                 Ana pencere, ayarlar, olay döngüsü
  components.py          Kartlar, rozetler, sürükle-bırak alanı, diyaloglar, tema
  inspector.py           Teknik Bilgi & EXIF Denetleyici penceresi
tests/
  test_command.py        FFmpeg komut kuralları + metadata / tarih / dosya zamanı testleri
```

Çalışma zamanında (repoya girmez): `tools\` (FFmpeg, FFprobe, ExifTool), `dist\` (EXE), `MP4_Duzeltildi\` (varsayılan çıktı klasörü), `build\` (PyInstaller ara çıktıları).

---

## Sorun giderme

| Belirti | Çözüm |
| --- | --- |
| Windows SmartScreen "Bilinmeyen yayımcı" uyarısı veriyor | EXE imzasız olduğu için normaldir: **Daha fazla bilgi → Yine de çalıştır** |
| Üst barda araçlar "Eksik" görünüyor | Araç rozetine tıklayıp **İndir / Güncelle** veya **Eksik Olanları Kur** |
| Araç indirme engellendi (proxy / güvenlik duvarı) | Manuel kurulum: FFmpeg'i `tools\ffmpeg\` içine `ffmpeg.exe` + `ffprobe.exe` olarak; ExifTool'u `tools\exiftool\` içine `exiftool.exe` + `exiftool_files\` klasörüyle birlikte çıkarın |
| Google Fotoğraflar'da tarih / saat kayıyor | Saat dilimini seçin (ör. `+03:00 (Türkiye)`) ve "Google Fotoğraflar saat dilimi kaymasını önle" açık olsun |
| Videolar hep 2010 tarihiyle görünüyor | Tarih kaynağı **Akıllı** (sahte tarihi atla) seçili olsun; sahte `2010:06:29 00:00:00` atlanır ve dosya tarihi yazılır |
| Eski PC'lerde dönüştürme yavaş | GPU yoksa otomatik olarak **CPU (x264)** fallback devreye girer; **Dengeli Boyut** modunu seçin |
| Çok büyük dosyalar oluşuyor | "Matematiksel Kayıpsız (Arşiv)" yerine **Birebir Retro**'ya (varsayılan) veya daha küçük dosya için **Dengeli Boyut**'a dönün |
| Sürükle-bırak çalışmıyor | `tkinterdnd2` yüklenememiş olabilir; butonlarla ekleme her zaman çalışır (uygulama çökmez) |

### Bilinen davranışlar

- ExifTool, RIFF AVI dosyalarına yazamaz (okuyabilir). Bu yüzden AVI kaynaklı metadata okunur ve MP4'e aktarılır; kaynak dosyanın kendisi hiçbir zaman değiştirilmez.
- ExifTool'un `-@` argfile biçimi her satırı tek argüman olarak alır ve tırnakları kaldırmaz; bu nedenle argümanlar tırnaksız, UTF-8, satır başına tek argüman olarak yazılır (Türkçe karakterli ve boşluklu yollar sorunsuz çalışır).
- Araç kaynakları: FFmpeg (https://www.gyan.dev/ffmpeg/builds/), ExifTool (https://exiftool.org).

---

## Lisans

Bu proje **MIT License** altında lisanslanmıştır — ayrıntı için [LICENSE](LICENSE) dosyasına bakın.