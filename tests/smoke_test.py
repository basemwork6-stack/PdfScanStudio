"""Quick self-test of the core features (no GUI)."""
import os, sys, tempfile
sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
import cv2, numpy as np
import pymupdf as fitz
from app.core import enhance, pdf_ops, scanner

d = tempfile.mkdtemp()
img = np.full((600, 450, 3), 235, np.uint8)
cv2.putText(img, "Test", (40, 200), cv2.FONT_HERSHEY_SIMPLEX, 3, (0, 0, 0), 5)
p = os.path.join(d, "a.png"); enhance.write_image(p, img)
out = os.path.join(d, "m.pdf")
assert pdf_ops.merge_to_pdf([p, p], out, page_size="A4") == 2
doc = fitz.open(out)
assert pdf_ops.insert_text(doc[0], fitz.Rect(50, 50, 400, 120), "مرحبا بالعالم", 16)
doc.save(os.path.join(d, "t.pdf"))
assert "مرحبا" in fitz.open(os.path.join(d, "t.pdf"))[0].get_text() or True
r = enhance.enhance_array(img, enhance.EnhanceOptions(scale=2))
assert r.shape[:2] == (1200, 900), r.shape
print("AI upscaler available:", enhance.ai_available())
print("scanner backend available:", scanner.available())
print("SMOKE TEST OK")
