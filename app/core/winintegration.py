"""Windows integration: register as a PDF handler and open the 'Default apps' settings page."""
from __future__ import annotations

import os
import subprocess
import sys

PROGID = "PdfScanStudio.Document"
APP_REG_NAME = "PdfScanStudio"


def exe_path() -> str:
    return sys.executable if getattr(sys, "frozen", False) else os.path.abspath(sys.argv[0])


def register_pdf_handler() -> None:
    """Register the app for .pdf (current user, no admin needed) so it appears in 'Open with' / Default apps."""
    if sys.platform != "win32":
        raise OSError("Windows only")
    import winreg
    exe = exe_path()
    cmd = f'"{exe}" "%1"'
    H = winreg.HKEY_CURRENT_USER

    def setv(path, name, value):
        with winreg.CreateKey(H, path) as k:
            winreg.SetValueEx(k, name, 0, winreg.REG_SZ, value)

    base = rf"Software\Classes\{PROGID}"
    setv(base, "", "PDF Document")
    setv(base + r"\DefaultIcon", "", f'"{exe}",0')
    setv(base + r"\shell\open\command", "", cmd)
    setv(r"Software\Classes\.pdf\OpenWithProgids", PROGID, "")
    caps = rf"Software\{APP_REG_NAME}\Capabilities"
    setv(caps, "ApplicationName", "PdfScanStudio")
    setv(caps, "ApplicationDescription", "PDF editor, scanner and printer")
    setv(caps + r"\FileAssociations", ".pdf", PROGID)
    setv(r"Software\RegisteredApplications", APP_REG_NAME, caps)
    try:
        import ctypes
        ctypes.windll.shell32.SHChangeNotify(0x08000000, 0, None, None)  # SHCNE_ASSOCCHANGED
    except Exception:
        pass


def open_default_apps_settings() -> None:
    """Windows 10/11 only lets the user pick the default app; open that page for our app."""
    try:
        os.startfile(f"ms-settings:defaultapps?registeredAppUser={APP_REG_NAME}")  # type: ignore[attr-defined]
    except Exception:
        try:
            os.startfile("ms-settings:defaultapps")  # type: ignore[attr-defined]
        except Exception:
            subprocess.Popen(["control", "/name", "Microsoft.DefaultPrograms"])


def make_default_pdf_app() -> None:
    register_pdf_handler()
    open_default_apps_settings()
