"""Scanner access on Windows through WIA (Windows Image Acquisition).

WIA works with almost every scanner / multifunction printer whose Windows driver is installed
(USB or network). All calls must run on the GUI thread (they open Windows dialogs).
"""
from __future__ import annotations

from .i18n import tr
import os
import sys
import tempfile
import time

WIA_FORMAT_PNG = "{B96B3CAF-0728-11D3-9D7B-0000F81EF32E}"
WIA_FORMAT_JPEG = "{B96B3CAE-0728-11D3-9D7B-0000F81EF32E}"
SCANNER_DEVICE_TYPE = 1

# WIA item property ids
PROP_INTENT = "6146"        # 1 colour, 2 grayscale, 4 black & white
PROP_H_RES = "6147"
PROP_V_RES = "6148"
PROP_H_EXTENT = "6151"
PROP_V_EXTENT = "6152"
PROP_DOC_HANDLING = "3088"  # 1 feeder, 2 flatbed
COLOR_MODES = {"color": 1, "gray": 2, "bw": 4}


class ScannerError(Exception):
    pass


def available() -> bool:
    return sys.platform == "win32"


def _client():
    if not available():
        raise ScannerError("المسح الضوئي متاح على نظام ويندوز فقط")
    try:
        import pythoncom  # noqa: F401
        import win32com.client
    except ImportError as e:  # pragma: no cover
        raise ScannerError("مكتبة pywin32 غير مثبتة") from e
    try:
        pythoncom.CoInitialize()
    except Exception:
        pass
    return win32com.client


def list_scanners() -> list[tuple[str, str]]:
    """Return [(device_id, name)] of installed WIA scanners."""
    wc = _client()
    try:
        mgr = wc.Dispatch("WIA.DeviceManager")
    except Exception as e:
        raise ScannerError("خدمة WIA غير متوفرة في ويندوز") from e
    result = []
    for i in range(1, mgr.DeviceInfos.Count + 1):
        info = mgr.DeviceInfos.Item(i)
        if info.Type == SCANNER_DEVICE_TYPE:
            name = info.Properties.Item("Name").Value
            result.append((info.DeviceID, str(name)))
    return result


def _set_prop(item, pid: str, value) -> None:
    try:
        props = item.Properties
        for i in range(1, props.Count + 1):
            p = props.Item(i)
            if str(p.PropertyID) == pid:
                p.Value = value
                return
    except Exception:
        pass  # device does not support that value -> keep the driver default


def _tmp_png() -> str:
    d = os.path.join(tempfile.gettempdir(), "pdf_scan_studio")
    os.makedirs(d, exist_ok=True)
    return os.path.join(d, f"scan_{int(time.time() * 1000)}.png")


def scan(device_id: str | None, dpi: int = 300, mode: str = "color", use_feeder: bool = False,
         show_ui: bool = False) -> list[str]:
    """Scan and return a list of saved PNG files (several when scanning from a document feeder)."""
    wc = _client()
    dialog = wc.Dispatch("WIA.CommonDialog")

    if show_ui:
        # The scanner's own Windows dialog (preview, crop, settings).
        try:
            image = dialog.ShowAcquireImage(SCANNER_DEVICE_TYPE, 0, 0, WIA_FORMAT_PNG, False, True, False)
        except Exception as e:
            raise ScannerError(tr("تعذر المسح:") + f" {e}") from e
        if image is None:
            return []
        path = _tmp_png()
        image.SaveFile(path)
        return [path]

    try:
        if device_id:
            mgr = wc.Dispatch("WIA.DeviceManager")
            device = None
            for i in range(1, mgr.DeviceInfos.Count + 1):
                info = mgr.DeviceInfos.Item(i)
                if info.DeviceID == device_id:
                    device = info.Connect()
                    break
            if device is None:
                raise ScannerError("الماسح غير متصل")
        else:
            device = dialog.ShowSelectDevice(SCANNER_DEVICE_TYPE, True, False)
    except ScannerError:
        raise
    except Exception as e:
        raise ScannerError(tr("تعذر الاتصال بالماسح:") + f" {e}") from e

    if use_feeder:
        try:
            for i in range(1, device.Properties.Count + 1):
                p = device.Properties.Item(i)
                if str(p.PropertyID) == PROP_DOC_HANDLING:
                    p.Value = 1
        except Exception:
            pass

    item = device.Items.Item(1)
    _set_prop(item, PROP_INTENT, COLOR_MODES.get(mode, 1))
    _set_prop(item, PROP_H_RES, dpi)
    _set_prop(item, PROP_V_RES, dpi)
    # full A4 width/height at the chosen resolution (driver clamps to its bed size)
    _set_prop(item, PROP_H_EXTENT, int(8.27 * dpi))
    _set_prop(item, PROP_V_EXTENT, int(11.69 * dpi))

    paths = []
    while True:
        try:
            image = dialog.ShowTransfer(item, WIA_FORMAT_PNG, False)
        except Exception as e:
            if paths:  # feeder empty -> done
                break
            raise ScannerError(tr("تعذر المسح (تأكد من تشغيل الماسح ووجود ورقة):") + f" {e}") from e
        path = _tmp_png()
        image.SaveFile(path)
        paths.append(path)
        if not use_feeder:
            break
    return paths
