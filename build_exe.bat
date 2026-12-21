@echo off
chcp 65001 >nul
setlocal enabledelayedexpansion
title Mini Kamera MP4 Dönüştürücü - Portable EXE Derleme

cd /d "%~dp0"

echo ============================================================
echo  Mini Kamera MP4 Dönüştürücü - Portable EXE Derleme
echo ============================================================
echo.

where python >nul 2>nul
if errorlevel 1 (
    echo [HATA] Python bulunamadı. Lütfen Python 3.10 veya üstünü kurup PATH'e ekleyin.
    echo         İndirme: https://www.python.org/downloads/windows/
    pause
    exit /b 1
)

echo Python sürümü:
python --version
echo.

python -m pip --version >nul 2>nul
if errorlevel 1 (
    echo [HATA] pip bulunamadı. "python -m ensurepip --upgrade" komutunu çalıştırın.
    pause
    exit /b 1
)

echo [1/4] Bağımlılıklar kuruluyor (customtkinter, pillow, tkinterdnd2, pyinstaller)...
python -m pip install --upgrade --disable-pip-version-check -r requirements.txt
if errorlevel 1 (
    echo [HATA] Bağımlılıklar kurulamadı. İnternet bağlantınızı kontrol edin.
    pause
    exit /b 1
)
echo.

echo [2/4] Uygulama ikonu (app_icon.ico) kontrol ediliyor...
if exist "app_icon.ico" (
    echo   app_icon.ico mevcut, yeniden üretilmedi.
) else (
    echo   app_icon.ico bulunamadı, generate_icon.py ile üretiliyor...
    python generate_icon.py
    if errorlevel 1 (
        echo [HATA] İkon üretilemedi.
        pause
        exit /b 1
    )
)
echo.

echo [3/4] PyInstaller ile tek dosyalık EXE derleniyor...
python -m PyInstaller --noconfirm --clean --onefile --windowed --name "MiniKameraMP4Fixer" --icon "app_icon.ico" --collect-all customtkinter --collect-all tkinterdnd2 --add-data "app_icon.ico;." main.py
if errorlevel 1 (
    echo [HATA] Derleme başarısız oldu. Yukarıdaki PyInstaller çıktısını kontrol edin.
    pause
    exit /b 1
)
echo.

echo [4/4] Derleme tamamlandı.
echo   Çıktı: dist\MiniKameraMP4Fixer.exe
echo.
echo   İpucu: FFmpeg, FFprobe ve ExifTool ilk açılışta uygulama tarafından otomatik
echo   indirilip EXE'nin yanındaki "tools" klasörüne kurulur. EXE + tools klasörünü
echo   birlikte USB ile taşırsanız diğer bilgisayarlarda internetsiz çalışır.
echo.

if exist "dist" (
    start "" explorer "%~dp0dist"
)

pause
endlocal
