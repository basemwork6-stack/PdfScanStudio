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
print("SMOKE TEST OK")
