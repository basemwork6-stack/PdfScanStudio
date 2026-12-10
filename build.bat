@echo off
chcp 65001 >nul
REM ===== بناء ملف PdfScanStudio.exe على ويندوز =====
REM يحتاج Python 3.10 او احدث من https://www.python.org (فعّل خيار Add python to PATH)
cd /d "%~dp0"
python -m venv .venv || goto :err
call .venv\Scripts\activate.bat
python -m pip install --upgrade pip
pip install -r requirements.txt pyinstaller || goto :err
pyinstaller --noconfirm --clean build.spec || goto :err
echo.
echo ==== تم! الملف موجود في: dist\PdfScanStudio.exe ====
pause
exit /b 0
:err
echo حدث خطأ اثناء البناء
pause
exit /b 1
