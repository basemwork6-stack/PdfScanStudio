# PyInstaller spec — builds a single PdfScanStudio.exe
# usage:  pyinstaller build.spec
block_cipher = None
excluded = [
    "PySide6.QtWebEngineCore", "PySide6.QtWebEngineWidgets", "PySide6.QtWebEngine", "PySide6.Qt3DCore",
    "PySide6.QtQuick", "PySide6.QtQml", "PySide6.QtMultimedia", "PySide6.QtCharts", "PySide6.QtDataVisualization",
    "PySide6.QtBluetooth", "PySide6.QtPositioning", "PySide6.QtLocation", "PySide6.QtSql", "PySide6.QtTest",
    "PySide6.QtNetworkAuth", "PySide6.QtPdf", "PySide6.QtPdfWidgets", "PySide6.QtQuick3D", "PySide6.QtSensors",
    "tkinter", "matplotlib", "scipy", "pandas", "IPython",
]
a = Analysis(
    ["main.py"],
    pathex=["."],
    datas=[("models/*.pb", "models"), ("assets/icon.ico", "assets")],
    hiddenimports=["win32com", "win32com.client", "pythoncom", "pywintypes"],
    excludes=excluded,
    noarchive=False,
)
pyz = PYZ(a.pure, a.zipped_data, cipher=block_cipher)
exe = EXE(
    pyz, a.scripts, a.binaries, a.zipfiles, a.datas, [],
    name="PdfScanStudio",
    icon="assets/icon.ico",
    console=False,
    upx=False,
    runtime_tmpdir=None,
)
