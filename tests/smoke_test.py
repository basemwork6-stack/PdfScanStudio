"""Quick self-test of the core features (no GUI)."""
import os, sys, tempfile, time
sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
import cv2, numpy as np
import pymupdf as fitz
from app.core import enhance, inpaint, pdf_ops, scanner, fonts
from app.core import i18n
from app.core.translations_en import EN

d = tempfile.mkdtemp()
img = np.full((600, 450, 3), 235, np.uint8)
cv2.putText(img, "Test", (40, 200), cv2.FONT_HERSHEY_SIMPLEX, 3, (0, 0, 0), 5)
p = os.path.join(d, "a.png"); enhance.write_image(p, img)
out = os.path.join(d, "m.pdf")
assert pdf_ops.merge_to_pdf([p, p], out, page_size="A4") == 2
doc = fitz.open(out)
assert pdf_ops.insert_text(doc[0], fitz.Rect(50, 50, 400, 120), "مرحبا بالعالم", 16)
assert pdf_ops.insert_text(doc[0], fitz.Rect(50, 150, 400, 220), "Hello Arial", 16, family="Arial")
pdf_ops.brush_stroke(doc[0], [(50, 300), (200, 320)], color=(1, 0, 0), width=20)
doc.save(os.path.join(d, "t.pdf"))
print("font file for Arial:", fonts.font_file("Arial"), "| Tahoma:", fonts.font_file("Tahoma"))
r = enhance.enhance_array(img, enhance.EnhanceOptions(scale=2))
assert r.shape[:2] == (1200, 900), r.shape
print("AI upscaler available:", enhance.ai_available(load=True))
print("LaMa model available:", inpaint.ai_available())
# object removal: a black square on a gradient must disappear
bg = np.tile(np.linspace(80, 200, 640, dtype=np.uint8)[None, :, None], (480, 1, 3))
obj = bg.copy(); cv2.rectangle(obj, (300, 200), (360, 260), (0, 0, 0), -1)
mask = np.zeros(obj.shape[:2], np.uint8); cv2.rectangle(mask, (295, 195), (365, 265), 255, -1)
t = time.time(); res = inpaint.remove_objects(obj, mask)
err = float(np.abs(res[200:260, 300:360].astype(int) - bg[200:260, 300:360].astype(int)).mean())
print(f"object removal error: {err:.1f} (took {time.time()-t:.1f}s, model session: {inpaint._session is not None})")
assert err < 25, err
if os.environ.get("CI"):
    assert enhance.ai_available(load=True) and inpaint.ai_available() and inpaint._session is not None, "AI models missing in CI build"
print("scanner backend available:", scanner.available())
assert len(EN) > 200

# phone sharing server: page, download, bad token
import urllib.request
from app.core import share
_tmpf = os.path.join(tempfile.gettempdir(), "share_test.txt")
open(_tmpf, "w").write("hello")
srv = share.ShareServer([_tmpf])
srv.start()
u = srv.url("127.0.0.1")
assert "share_test.txt" in urllib.request.urlopen(u, timeout=10).read().decode()
assert urllib.request.urlopen(u + "f/0/share_test.txt", timeout=10).read() == b"hello"
assert len(share.qr_png(u)) > 100
srv.stop()
print("share server OK")

# Windows built-in OCR (for copying text from scanned pages)
from app.core import ocr
print("OCR available:", ocr.available(), ocr.languages())
if ocr.available():
    import cv2, numpy as np
    img = np.full((160, 900, 3), 255, np.uint8)
    cv2.putText(img, "Hello OCR test 2026", (20, 100), cv2.FONT_HERSHEY_SIMPLEX, 2.0, (0, 0, 0), 4)
    t0 = time.time()
    txt = ocr.recognize(img)
    print("OCR result:", repr(txt), f"{time.time() - t0:.2f}s")
    assert txt and "OCR" in txt.upper(), "OCR failed"
# document tools: Word/Excel <-> PDF, summary (all built-in)
import zipfile
from app.core import office, summarize as summ
_d = tempfile.mkdtemp()
_src = os.path.join(_d, "t.pdf")
_doc = fitz.open()
_pg = _doc.new_page()
_pg.insert_text((72, 72), "Quarterly sales report. Sales grew strongly this quarter.", fontsize=12)
_doc.save(_src)
office.pdf_to_docx(_src, os.path.join(_d, "t.docx"))
assert "word/document.xml" in zipfile.ZipFile(os.path.join(_d, "t.docx")).namelist()
office.pdf_to_xlsx(_src, os.path.join(_d, "t.xlsx"))
_sheets = office.read_xlsx(os.path.join(_d, "t.xlsx"))
assert _sheets and "Quarterly" in " ".join(_sheets[0][1][0]), _sheets
_w = office._Docx(); _w.para([("مرحبا Hello", 12, True, None)], rtl=True); _w.save(os.path.join(_d, "w.docx"))
print("docx->pdf:", office.office_to_pdf(os.path.join(_d, "w.docx"), os.path.join(_d, "w.pdf"), prefer_office=False))
office.write_xlsx(os.path.join(_d, "x.xlsx"), [("S", [["a", "1"], ["b", "2"]])])
office.office_to_pdf(os.path.join(_d, "x.xlsx"), os.path.join(_d, "x.pdf"), prefer_office=False)
assert fitz.open(os.path.join(_d, "w.pdf")).page_count >= 1 and fitz.open(os.path.join(_d, "x.pdf")).page_count >= 1
_s, _k = summ.summarize("The cat sat on the mat. Cats like mats very much. The dog barked loudly at night.", 0.5)
assert _s and _k, (_s, _k)
print("document tools OK")
# v3.1: exact-layout PDF -> Word / PowerPoint / Excel, PowerPoint -> PDF, scanner tools
from app.core import convert, paper_scan, scan_tools, xlsx_exact
_t = os.path.join(_d, "tab.pdf")
_doc = fitz.open()
_pg = _doc.new_page()
_pg.insert_text((72, 60), "Title line", fontsize=16)
for _r in range(4):
    for _c in range(3):
        _rc = fitz.Rect(72 + _c * 120, 100 + _r * 24, 192 + _c * 120, 124 + _r * 24)
        _pg.draw_rect(_rc, color=(0, 0, 0), width=0.8)
        _pg.insert_text((_rc.x0 + 4, _rc.y1 - 7), f"R{_r}C{_c}", fontsize=10)
_doc.save(_t)
print("docx:", office.convert_pdf_to(_t, os.path.join(_d, "e.docx"), "docx", "exact"))
assert "R2C1" in zipfile.ZipFile(os.path.join(_d, "e.docx")).read("word/document.xml").decode()
print("pptx:", office.convert_pdf_to(_t, os.path.join(_d, "e.pptx"), "pptx"))
assert "ppt/slides/slide1.xml" in zipfile.ZipFile(os.path.join(_d, "e.pptx")).namelist()
print("pptx->pdf:", office.office_to_pdf(os.path.join(_d, "e.pptx"), os.path.join(_d, "e2.pdf"), prefer_office=False))
assert "R2C1" in fitz.open(os.path.join(_d, "e2.pdf"))[0].get_text()
office.convert_pdf_to(_t, os.path.join(_d, "e.xlsx"), "xlsx")
_x = zipfile.ZipFile(os.path.join(_d, "e.xlsx")).read("xl/worksheets/sheet1.xml").decode()
assert "R2C1" in _x and "<cols>" in _x, _x[:400]
_img = np.full((400, 600, 3), 230, np.uint8)
cv2.putText(_img, "Book", (40, 200), cv2.FONT_HERSHEY_SIMPLEX, 2, (0, 0, 0), 3)
assert scan_tools.magic_clean(_img).shape == _img.shape and len(scan_tools.split_book(_img)) == 2
assert scan_tools.add_timestamp(_img).shape == _img.shape
_sheet, _n = scan_tools.id_sheet(scan_tools.crop_id(_img, 40, 60), 210, 297)
assert _n > 4, _n
# a photographed sheet with a shadow on a dark table comes out like a page from a scanner
_ph = cv2.imread(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "android", "ci", "paper_photo.jpg"))
_q = paper_scan.corners(_ph)
assert _q is not None
_pg = paper_scan.scan(_ph)
assert (_pg.min(axis=2) > 250).mean() > 0.6 and (_pg.max(axis=2) < 80).mean() > 0.01, "paper is not white or ink not dark"
assert (_pg[:20].min(axis=2) > 240).mean() > 0.98 and (_pg[-20:].min(axis=2) > 240).mean() > 0.98, "table left at the edge"
# a bent sheet becomes flat
from app.core import unwarp
_ph = cv2.imread(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "android", "ci", "bent_photo.jpg"))
_m = unwarp.find(cv2.resize(_ph, None, fx=0.8, fy=0.8, interpolation=cv2.INTER_AREA))
assert _m is not None and _m.edges and _m.bend > 0.01 and abs(_m.ratio - 1.414) < 0.03, _m
_pg = paper_scan.scan(_ph)
_m2 = unwarp.find(cv2.resize(_pg, None, fx=0.7, fy=0.7, interpolation=cv2.INTER_AREA))
print("bent sheet: %.4f -> %.4f" % (_m.bend, _m2.bend))
assert _m2.bend < 0.003, "still bent"
# the photo ends before the sheet does: the other three edges are followed all the same
_m3 = unwarp.find(cv2.resize(_ph[:int(_ph.shape[0] * 0.8)], None, fx=0.8, fy=0.8, interpolation=cv2.INTER_AREA))
assert _m3 is not None and _m3.edges and _m3.cut_off, _m3
assert paper_scan.scan(np.full((300, 200, 3), 90, np.uint8)).ndim == 3
if sys.platform == "win32" and ocr.available():
    _o = np.full((120, 700, 3), 255, np.uint8)
    cv2.putText(_o, "Hello layout 2026", (20, 80), cv2.FONT_HERSHEY_SIMPLEX, 1.6, (0, 0, 0), 3)
    _lines = ocr.recognize_lines(_o)
    print("OCR lines:", _lines)
    assert _lines and _lines[0][1][2] > _lines[0][1][0]
print("word available:", office.word_available())
print("v3.1 converters OK")
# v3.5: movable / resizable / croppable pictures on a page
os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
from PySide6.QtWidgets import QApplication as _QA
from PySide6.QtGui import QImage as _QI, QColor as _QC
_qa = _QA.instance() or _QA([])
from app.gui.editor_tab import EditorTab as _ET, ImageObj as _IO
_pd = fitz.open(); _pd.new_page(); _pp = os.path.join(d, "img_page.pdf"); _pd.save(_pp); _pd.close()
_ed = _ET(); _ed.open_file(_pp)
_qi = _QI(300, 150, _QI.Format_RGB32); _qi.fill(_QC("red"))
_ed.add_image(_qi, center=fitz.Point(200, 300))
_io = [o for o in _ed.text_objs if isinstance(o, _IO)][0]
_ed.scale_image(_io, 1.5)
_out = _ed.burned_copy()
assert len(_out[0].get_image_info()) == 1, _out[0].get_image_info()
_ed.dirty = False
print("v3.5 picture objects OK")
print("SMOKE TEST OK")
