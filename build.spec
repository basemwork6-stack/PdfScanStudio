# PyInstaller spec — builds dist/BSMScanner/ (one-folder build: starts much faster than one-file)
# usage:  pyinstaller build.spec
import glob
import os
from PyInstaller.utils.hooks import collect_data_files

excluded = [
    "PySide6.QtWebEngineCore", "PySide6.QtWebEngineWidgets", "PySide6.QtWebEngine", "PySide6.Qt3DCore",
    "PySide6.QtQuick", "PySide6.QtQml", "PySide6.QtMultimedia", "PySide6.QtCharts", "PySide6.QtDataVisualization",
    "PySide6.QtBluetooth", "PySide6.QtPositioning", "PySide6.QtLocation", "PySide6.QtSql", "PySide6.QtTest",
    "PySide6.QtNetworkAuth", "PySide6.QtPdf", "PySide6.QtPdfWidgets", "PySide6.QtQuick3D", "PySide6.QtSensors",
    "PySide6.QtNetwork", "PySide6.QtOpenGL", "PySide6.QtOpenGLWidgets", "PySide6.QtSvg", "PySide6.QtXml",
    "PySide6.QtDBus", "PySide6.QtConcurrent", "PySide6.QtHelp", "PySide6.QtUiTools", "PySide6.QtDesigner",
    "tkinter", "matplotlib", "scipy", "pandas", "IPython",
    "PIL", "setuptools", "pkg_resources",
]

# files that are never used by this app (big Qt parts, software OpenGL, translations ...)
DROP = ("opengl32sw", "d3dcompiler", "qt6quick", "qt6qml", "qt6pdf", "qt6network", "qt6opengl", "qt6svg",
        "qt6virtualkeyboard", "qt6webengine", "qtwebview_webengine", "qt6webviewquick", "qt6multimedia", "qt6charts", "qt6designer", "qt6dbus",
        "/translations/", "qtvirtualkeyboard", "qwebgl", "qminimal", "qoffscreen",
        "qdirect2d", "qnetworklistmanager", "qtuiotouchplugin", "qsvg", "qpdf", "qtiff", "qwebp", "qicns",
        "qtga", "qwbmp", "qcertonly", "qschannel", "qopensslbackend",
        "opencv_videoio_ffmpeg", "pymupdf/layout/resources", "pymupdf/mupdf-devel")


def keep(entry):
    name = entry[0].lower().replace("\\", "/")
    return not any(d.replace("\\\\", "/") in name for d in DROP)
# the LaMa model (~200 MB) is NOT bundled: the app downloads it on first use to keep the installer small
datas = [(f, "models") for f in glob.glob("models/*.pb")]
datas += [("assets/icon.ico", "assets"), ("assets/splash.png", "assets")]
datas += [(f, "assets/fonts") for f in glob.glob("assets/fonts/*")]
datas += [(f, "assets/templates") for f in glob.glob("assets/templates/*")]
datas += [(f, "shared/office") for f in glob.glob("shared/office/*")]   # Word/Excel/PowerPoint editor page
datas += collect_data_files("qtawesome")

a = Analysis(
    ["main.py"],
    pathex=["."],
    datas=datas,
    hiddenimports=["win32com", "win32com.client", "pythoncom", "pywintypes", "onnxruntime", "app.core.translations_en",
                   "PySide6.QtWebView", "segno", "winrt.system", "winrt.windows.media.ocr", "winrt.windows.graphics.imaging",
                   "winrt.windows.globalization", "winrt.windows.foundation", "winrt.windows.foundation.collections",
                   "winrt.windows.storage.streams"],
    excludes=excluded,
    noarchive=False,
)
# the part of Qt that shows Windows' web view (the editor of Word, Excel and PowerPoint files) is a plugin PyInstaller does not know
import PySide6
_plugin = glob.glob(os.path.join(os.path.dirname(PySide6.__file__), "plugins", "webview", "qtwebview_webview2.dll"))
a.binaries += [(os.path.join("PySide6", "plugins", "webview", os.path.basename(p)), p, "BINARY") for p in _plugin]
a.binaries = [b for b in a.binaries if keep(b)]
a.datas = [d for d in a.datas if keep(d)]
pyz = PYZ(a.pure, a.zipped_data)
exe = EXE(
    pyz, a.scripts, [],
    exclude_binaries=True,
    name="BSMScanner",
    icon="assets/icon.ico",
    console=False,
    upx=False,
)
coll = COLLECT(exe, a.binaries, a.zipfiles, a.datas, strip=False, upx=False, name="BSMScanner")
