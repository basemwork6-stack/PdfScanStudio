# PyInstaller spec — builds dist/PdfScanStudio/ (one-folder build: starts much faster than one-file)
# usage:  pyinstaller build.spec
import glob
from PyInstaller.utils.hooks import collect_data_files

excluded = [
    "PySide6.QtWebEngineCore", "PySide6.QtWebEngineWidgets", "PySide6.QtWebEngine", "PySide6.Qt3DCore",
    "PySide6.QtQuick", "PySide6.QtQml", "PySide6.QtMultimedia", "PySide6.QtCharts", "PySide6.QtDataVisualization",
    "PySide6.QtBluetooth", "PySide6.QtPositioning", "PySide6.QtLocation", "PySide6.QtSql", "PySide6.QtTest",
    "PySide6.QtNetworkAuth", "PySide6.QtPdf", "PySide6.QtPdfWidgets", "PySide6.QtQuick3D", "PySide6.QtSensors",
    "tkinter", "matplotlib", "scipy", "pandas", "IPython",
]
datas = [(f, "models") for f in glob.glob("models/*.pb") + glob.glob("models/*.onnx")]
datas += [("assets/icon.ico", "assets"), ("assets/splash.png", "assets")]
datas += collect_data_files("qtawesome")

a = Analysis(
    ["main.py"],
    pathex=["."],
    datas=datas,
    hiddenimports=["win32com", "win32com.client", "pythoncom", "pywintypes", "onnxruntime", "app.core.translations_en"],
    excludes=excluded,
    noarchive=False,
)
pyz = PYZ(a.pure, a.zipped_data)
exe = EXE(
    pyz, a.scripts, [],
    exclude_binaries=True,
    name="PdfScanStudio",
    icon="assets/icon.ico",
    console=False,
    upx=False,
)
coll = COLLECT(exe, a.binaries, a.zipfiles, a.datas, strip=False, upx=False, name="PdfScanStudio")
