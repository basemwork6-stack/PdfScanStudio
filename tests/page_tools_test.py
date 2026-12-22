"""The page tools of the editor on a made-up page: changing a line, mosaic, stamp, handwriting removal, ID sheets.

Usage: python tests/page_tools_test.py [folder for screenshots]
"""
import os
import sys
import tempfile

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
import cv2
import numpy as np
import pymupdf as fitz
from PySide6.QtCore import QPointF, QRectF
from PySide6.QtWidgets import QApplication

app = QApplication(sys.argv)
from app.core import page_edit, pdf_ops, scan_tools
from app.gui.editor_tab import EditorTab, ImageObj, TextObj
from app.gui.stamp_dialog import StampDialog, draw_stamp

shots = sys.argv[1] if len(sys.argv) > 1 else tempfile.mkdtemp()
os.makedirs(shots, exist_ok=True)

doc = fitz.open()
page = doc.new_page(width=595, height=842)
page.draw_rect(fitz.Rect(40, 60, 555, 110), color=None, fill=(0.85, 0.92, 1))
pdf_ops.insert_text(page, fitz.Rect(50, 70, 545, 110), "فاتورة رقم 1520 لشهر أكتوبر", 18)
pdf_ops.insert_text(page, fitz.Rect(50, 130, 545, 160), "Total amount: 4500 dollars", 14, family="Arial")
pdf_ops.insert_text(page, fitz.Rect(50, 160, 545, 190), "Account number 99887766", 14, family="Arial")
page.add_ink_annot([[(100, 400), (200, 430), (300, 390)]]).update()
doc = fitz.open("pdf", doc.tobytes())

ed = EditorTab()
ed.resize(1000, 900)
ed.load_doc(doc, os.path.join(shots, "t.pdf"))
ed.set_zoom(1.0)
ed.show()


def shot(name):
    ed.render()
    ed.burned_copy()[0].get_pixmap(dpi=110).save(os.path.join(shots, name + ".png"))


def text():
    return " ".join(ed.burned_copy()[0].get_text().split())


def click(part):
    ln = next(n for n in ed._lines() if part in n.text)
    ed.on_click(QPointF((ln.rect[0] + ln.rect[2]) / 2, (ln.rect[1] + ln.rect[3]) / 2))
    return ln


ed.set_tool("edit_text")
app.processEvents()
ed.grab().save(os.path.join(shots, "window.png"))
before = ed.burned_copy()[0].get_pixmap(dpi=144)
assert len(ed._lines()) == 3, [n.text for n in ed._lines()]
shot("before")

# a line that is opened and left alone stays as it was
click("Total")
ed.commit_inline()
assert not ed.text_objs and ed.doc[0].get_text().count("Total") == 1 and not ed.undo_stack
print("untouched line: put back")

# the text box falls on the letters it replaces
for part in ("Total", "1520"):
    click(part)
    obj = ed._inline.obj
    ed._replacing = None
    ed.commit_inline()
    after = ed.burned_copy()[0].get_pixmap(dpi=144)
    a, b = (np.frombuffer(p.samples, np.uint8).reshape(p.height, p.width, 3) for p in (before, after))
    ink = [np.nonzero(np.abs(i[int(obj.rect[1] * 2):int(obj.rect[3] * 2) + 2].astype(int) - 238).max(2) > 90)[1] for i in (a, b)]
    print(part, "columns before", ink[0].min(), ink[0].max(), "after", ink[1].min(), ink[1].max())
    assert abs(ink[0].min() - ink[1].min()) < 8 and abs(ink[0].max() - ink[1].max()) < 8
    ed.undo()

click("Total")
ed._inline.setPlainText("Total amount: 7300 dollars")
ed.commit_inline()
shot("edited")
assert "7300" in text() and "4500" not in text() and "99887766" in text(), text()
print("line changed")

# mosaic: the hidden number is not in the file any more
ed.set_tool("mosaic")
ed.on_rect(QRectF(QPointF(150, 150), QPointF(260, 185)))
ed.on_rect(QRectF(QPointF(90, 380), QPointF(310, 440)))
shot("mosaic")
assert "99887766" not in text() and "7300" in text() and not list(ed.doc[0].annots() or []), text()
ed.undo()
ed.undo()
assert "99887766" in text()
print("mosaic: text removed, undo brings it back")

# stamps
for shape in ("box", "circle", "plain"):
    img = draw_stamp("معتمد", "مؤسسة النور للتجارة والمقاولات", shape, "#c62828", True)
    assert not img.isNull()
    img.save(os.path.join(shots, f"stamp_{shape}.png"))
    ed.add_image(img, center=fitz.Point(300, 600))
assert sum(isinstance(o, ImageObj) for o in ed.text_objs) == 3
dlg = StampDialog(ed)
dlg.show()
app.processEvents()
dlg.grab().save(os.path.join(shots, "dialog.png"))
dlg.close()
print("stamps placed")

# handwriting: blue ink goes, black print stays
sheet = np.full((1684, 1190, 3), 250, np.uint8)
cv2.putText(sheet, "Question 1: 12 + 30 =", (100, 300), cv2.FONT_HERSHEY_SIMPLEX, 1.6, (20, 20, 20), 4)
cv2.putText(sheet, "42", (800, 300), cv2.FONT_HERSHEY_SCRIPT_SIMPLEX, 2.4, (190, 60, 30), 5)
scan = fitz.open()
pg = scan.new_page(width=595, height=842)
pg.insert_image(pg.rect, stream=cv2.imencode(".png", sheet)[1].tobytes())
patch = page_edit.ink_patch(scan.tobytes(), 0, False)
pdf_ops.insert_patch(pg, pg.rect, *patch)
got = page_edit._picture(pg, pg.rect, 2)
cv2.imwrite(os.path.join(shots, "ink.png"), got[:, :, ::-1])
assert got[230:330, 790:920].min() > 200 and got[250:310, 100:700].min() < 80
print("handwriting removed")

# a line of a scan, read with Windows OCR and changed
lines = page_edit.scan_lines(scan.tobytes(), 0)
if lines is None:
    print("no OCR here: scan lines not tested")
else:
    print("scan lines:", [n.text for n in lines])
    ed.load_doc(fitz.open("pdf", scan.tobytes()), os.path.join(shots, "s.pdf"))
    ed.set_zoom(1.0)
    ed._page_lines[ed._line_key()] = lines
    ed.set_tool("edit_text")
    ln = click("Question")
    ed._inline.setPlainText("Question 7")
    ed.commit_inline()
    shot("scan_edited")
    assert "Question 7" in text() and all("Question" not in n.text for n in ed._lines())
    print("scan line changed")

# ID sheets
glass = np.full((3508, 2480, 3), 248, np.uint8)
cv2.rectangle(glass, (300, 400), (300 + 1011, 400 + 638), (190, 150, 90), -1)
page_ = scan_tools.id_page([glass, glass], "card")
cv2.imwrite(os.path.join(shots, "id.png"), cv2.resize(page_, None, fx=.25, fy=.25))
rows = np.nonzero((page_ < 200).any(axis=(1, 2)))[0]
cols = np.nonzero((page_ < 200).any(axis=(0, 2)))[0]
assert abs((cols.max() - cols.min()) / 300 * 25.4 - 85.6) < 4, (cols.min(), cols.max())
assert scan_tools.id_page([glass], "certificate").shape[1] > 3000 and scan_tools.id_page([glass], "passport").shape[0] > 3000
print("ID sheets OK, card", round((cols.max() - cols.min()) / 300 * 25.4, 1), "mm")
ed.dirty = False
print("page tools OK")
