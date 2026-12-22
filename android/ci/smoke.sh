#!/bin/bash
# End-to-end smoke test on an emulator. Prints screenshots as base64 between markers and any crash.
set -x
PKG=com.bsm.scanner
shot() {
  adb exec-out screencap -p > /tmp/s.png
  python3 -c "from PIL import Image; im=Image.open('/tmp/s.png').convert('RGB'); im=im.resize((im.width*2//5, im.height*2//5)); im.save('/tmp/s.jpg', quality=60)"
  set +x
  echo "=====SHOT $1 BEGIN"
  base64 -w 0 /tmp/s.jpg | fold -w 3000 | sed 's/^/B64 /'
  echo "=====SHOT $1 END"
  set -x
}
# tap the centre of the first node whose text or content-desc matches $1
scroll_tools() {
  adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; adb pull /sdcard/ui.xml /tmp/ui.xml >/dev/null 2>&1
  y=$(python3 -c "import re;x=open('/tmp/ui.xml',encoding='utf-8').read();m=re.search(r'resource-id=\"[^\"]*:id/toolsScroll\"[^>]*bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]',x);print((int(m.group(2))+int(m.group(4)))//2 if m else 400)")
  echo "scroll tools at y=$y"; if [ "$1" = back ]; then adb shell input swipe 950 $y 150 $y 300; else adb shell input swipe 150 $y 950 $y 300; fi; sleep 1
}
tap_text() {
  rm -f /tmp/ui.xml
  adb shell rm -f /sdcard/ui.xml
  for i in 1 2 3; do
    adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1
    adb pull /sdcard/ui.xml /tmp/ui.xml >/dev/null 2>&1 && break
    sleep 1
  done
  [ -f /tmp/ui.xml ] || { echo "NO UI DUMP for $1"; return; }
  if grep -q "isn&apos;t responding\|isn't responding" /tmp/ui.xml; then
    python3 - <<'PY'
import re,subprocess
x=open('/tmp/ui.xml',encoding='utf-8').read()
for n in re.findall(r'<node [^>]*>',x):
    if ' text="Wait"' in n:
        b=list(map(int,re.findall(r'\d+',re.search(r'bounds="([^"]*)"',n).group(1))))
        subprocess.run(["adb","shell","input","tap",str((b[0]+b[2])//2),str((b[1]+b[3])//2)])
PY
    sleep 3
    adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1
    adb pull /sdcard/ui.xml /tmp/ui.xml >/dev/null 2>&1
  fi
  python3 - "$1" <<'PY'
import re,sys,subprocess
t=sys.argv[1]
x=open('/tmp/ui.xml',encoding='utf-8').read()
for m in re.finditer(r'<node [^>]*>',x):
    n=m.group(0)
    tx=re.search(r' text="([^"]*)"',n).group(1); cd=re.search(r'content-desc="([^"]*)"',n).group(1)
    if tx==t or cd==t:
        b=list(map(int,re.findall(r'\d+',re.search(r'bounds="([^"]*)"',n).group(1))))
        cx=(b[0]+b[2])//2; cy=(b[1]+b[3])//2
        print("tap",t,cx,cy); subprocess.run(["adb","shell","input","tap",str(cx),str(cy)]); sys.exit(0)
print("NOT FOUND:",t, "| texts:", [a for a in re.findall(r' text="([^"]+)"',x)][:40])
PY
  sleep 2
}
crashes() { timeout 60 adb logcat -d -b crash | tail -60 || true; }

adb shell settings put global hide_error_dialogs 1
adb shell settings put global anr_show_background 0
sleep 40
adb install -r BSM-scanner-x86_64.apk
adb logcat -c
adb shell am start -n $PKG/.MainActivity; sleep 6
shot lang
tap_text "العربية"; sleep 3
shot home_ar
# editor
adb push sample.pdf /data/local/tmp/sample.pdf
adb shell chmod 644 /data/local/tmp/sample.pdf
adb shell am start -a android.intent.action.VIEW -d file:///data/local/tmp/sample.pdf -t application/pdf -n $PKG/.EditorActivity
sleep 6
shot editor
# full screen reading + double-tap / pinch zoom
read W H <<< $(adb shell wm size | tail -1 | sed 's/.*: //; s/x/ /')
tap_text "ملء الشاشة"; sleep 2
# the system shows a one-time "Viewing full screen" hint
tap_text "Got it"; tap_text "GOT IT"; sleep 1
shot fullscreen
adb shell "input tap $((W/2)) $((H/2)); input tap $((W/2)) $((H/2))"; sleep 3
shot fullscreen_zoom
adb shell input swipe $((W/2)) $((H*2/3)) $((W/2)) $((H/3)) 400; sleep 2
shot zoom_scrolled
tap_text "الخروج من ملء الشاشة"; sleep 2
shot fullscreen_exit
# large system font and display size: tool labels must stay readable
adb shell settings put system font_scale 1.3
adb shell wm density $(( $(adb shell wm density | tail -1 | sed 's/.*: //' | tr -d '\r') * 115 / 100 ))
sleep 4
shot editor_bigfont
adb shell settings put system font_scale 1.0
adb shell wm density reset
sleep 4
tap_text "تغطية"; sleep 1
adb shell input swipe 300 900 800 900 600; sleep 1
shot brush
tap_text "نص"; sleep 1
adb shell input tap 400 1000; sleep 2
adb shell input text "Hello"; sleep 1
shot text_inline
tap_text "تم"; sleep 2
shot text_added
adb shell input swipe 420 1010 600 1300 800; sleep 2
shot text_moved
tap_text "لون النص من الملف (قطّارة)"; sleep 1
shot text_pick_mode
adb shell input tap 320 1500; sleep 2
shot text_color
tap_text "إزالة ذكية"; sleep 1
adb shell input swipe 500 1300 700 1300 500; sleep 1
shot ai_mask
tap_text "إزالة"; sleep 2
shot ai_prompt
tap_text "الوضع السريع"; sleep 8
shot ai_done
scroll_tools
tap_text "نسخ نص"; sleep 1
adb shell input swipe 200 820 950 1500 900; sleep 3
shot copy_text
tap_text "نسخ"; sleep 1
scroll_tools back
tap_text "نص"; sleep 1
tap_text "لصق نص"; sleep 2
shot pasted
scroll_tools
tap_text "قص"; sleep 2
shot crop
tap_text "إلغاء"; sleep 1
scroll_tools
tap_text "الصفحات"; sleep 3
shot pages
tap_text "حفظ"; sleep 5
shot save
adb shell input keyevent KEYCODE_BACK; sleep 2
adb shell input keyevent KEYCODE_BACK; sleep 2
shot unsaved
tap_text "تجاهل"; sleep 2
# insert a picture: move it, resize it from a corner, crop it, place it
adb push sample_image.png /data/local/tmp/sample_image.png; adb shell chmod 644 /data/local/tmp/sample_image.png
adb logcat -c
adb shell am start -a android.intent.action.VIEW -d file:///data/local/tmp/sample.pdf -t application/pdf -n $PKG/.EditorActivity --es bsm_test_image /data/local/tmp/sample_image.png
sleep 6
shot image_placed
stamp() { adb logcat -d -s BSMTEST:I | grep "stamp " | tail -1 | sed 's/.*stamp //' | tr -d '\r'; }
S=$(stamp); echo "stamp at: $S"
if [ -n "$S" ]; then
  set -- $S; cx=$(( ($1 + $3) / 2 )); cy=$(( ($2 + $4) / 2 ))
  adb shell input swipe $cx $cy $((cx - 120)) $((cy + 250)) 900; sleep 2
  shot image_moved
  S=$(stamp); echo "after move: $S"; set -- $S
  adb shell input swipe $3 $4 $(( $3 + 150 )) $(( $4 + 60 )) 900; sleep 2
  shot image_resized
  echo "after resize: $(stamp)"
fi
tap_text "قص الصورة"; sleep 4
shot image_crop
# drag the right side handle of the crop frame to the left (keep the left part)
SZ=$(adb shell wm size | tail -1 | sed 's/.*: //' | tr -d '\r'); SW=${SZ%x*}; SH=${SZ#*x}
DN=$(adb shell wm density | tail -1 | sed 's/.*: //' | tr -d '\r')
HX=$(( SW - 20 * DN / 160 )); HY=$(( SH / 2 ))
adb shell input swipe $HX $HY $(( HX - SW * 2 / 5 )) $HY 900; sleep 1
shot image_crop_frame
tap_text "تطبيق"; sleep 4
shot image_cropped
echo "after crop: $(stamp)"
tap_text "تثبيت"; sleep 2
shot image_fixed
adb shell input keyevent KEYCODE_BACK; sleep 2
tap_text "تجاهل"; sleep 2
# v2 home: tools tab, me tab, merge, enhance, settings
adb shell am start -n $PKG/.MainActivity; sleep 3
shot home_v2
tap_text "دمج"; sleep 3
shot merge
adb shell input keyevent KEYCODE_BACK; sleep 2
tap_text "الأدوات"; sleep 2
shot tools
tap_text "التحرير"; sleep 2
shot tools_edit
tap_text "استعادة الصورة"; sleep 3
shot enhance
adb shell input keyevent KEYCODE_BACK; sleep 2
tap_text "أدوات مساعدة"; sleep 2
shot tools_helpers
tap_text "أنا"; sleep 2
shot me
adb shell input swipe 500 1600 500 500 400; sleep 1
shot me_contact
adb shell input swipe 500 500 500 1600 400; sleep 1
tap_text "الإعدادات"; sleep 3
shot settings
tap_text "مجلد الحفظ"; sleep 2
shot save_folder
tap_text "اختيار مجلد"; sleep 4
shot folder_picker
adb shell input keyevent KEYCODE_BACK; sleep 2
adb shell input keyevent KEYCODE_BACK; sleep 2
# camera modes (emulator virtual camera)
adb shell pm grant $PKG android.permission.CAMERA
tap_text "الرئيسية"; sleep 2
tap_text "بطاقة الهوية"; sleep 6
shot camera_id
tap_text "كتاب"; sleep 3
shot camera_book
adb shell input keyevent KEYCODE_BACK; sleep 2
tap_text "رمز QR"; sleep 5
shot camera_qr
adb shell input keyevent KEYCODE_BACK; sleep 2
tap_text "مسح ضوئي"; sleep 5
tap_text "مستند"; sleep 3
tap_text "التقاط"; sleep 6
shot camera_review
adb shell input keyevent KEYCODE_BACK; sleep 2
tap_text "تجاهل"; sleep 2
# Word, Excel, PowerPoint: open in the editor, type, save
for f in sample.docx sample.xlsx sample.pptx; do adb push $f /data/local/tmp/$f; adb shell chmod 666 /data/local/tmp/$f; done
O=application/vnd.openxmlformats-officedocument
office() {
  adb logcat -c
  adb shell am start -a android.intent.action.VIEW -d file:///data/local/tmp/$1 -t $O.$2 -n $PKG/.OfficeEditActivity
  for i in $(seq 30); do sleep 1; adb logcat -d -s BSMTEST:I | grep -q "office ready" && break; done
  adb logcat -d -s BSMTEST:I | grep "office ready" || echo "OFFICE NOT READY $1"
  sleep 1
}
office sample.docx wordprocessingml.document
shot office_docx
adb shell input tap $((W/2)) $((H*2/5)); sleep 2
adb shell input text "Hello"; sleep 2
shot office_docx_typed
adb shell input keyevent KEYCODE_BACK; sleep 1   # the keyboard
adb shell input keyevent KEYCODE_BACK; sleep 2
shot office_unsaved
tap_text "حفظ"; sleep 4
shot office_docx_saved
adb pull /data/local/tmp/sample.docx /tmp/edited.docx && unzip -p /tmp/edited.docx word/document.xml | grep -o "Hello" | head -1 | sed 's/^/IN THE FILE: /'
adb shell ls "/sdcard/Download/BSM*Scanner/"
office sample.xlsx spreadsheetml.sheet
shot office_xlsx
adb shell input tap $((W/2)) $((H/2)); sleep 1; adb shell input text "77"; adb shell input keyevent KEYCODE_ENTER; sleep 2
shot office_xlsx_typed
adb shell input keyevent KEYCODE_BACK; sleep 1; adb shell input keyevent KEYCODE_BACK; sleep 2
tap_text "تجاهل"; sleep 2
office sample.pptx presentationml.presentation
shot office_pptx
adb shell input keyevent KEYCODE_BACK; sleep 2
adb shell am start -a android.intent.action.VIEW -d file:///data/local/tmp/sample.pdf -t application/pdf -n $PKG/.EditorActivity; sleep 6
tap_text "إضافة صفحات"; sleep 2
shot add_menu
tap_text "صفحة فارغة"; sleep 5
shot page_added
adb shell input keyevent KEYCODE_MENU; sleep 2
shot editor_menu
tap_text "ملخص PDF"; sleep 6
shot summary
tap_text "نسخ كل النقاط"; sleep 1
tap_text "إغلاق"; sleep 1
adb shell input keyevent KEYCODE_MENU; sleep 2
tap_text "تحويل PDF إلى Word"; sleep 6
shot to_word
tap_text "إغلاق"; sleep 1
adb shell input keyevent KEYCODE_MENU; sleep 2
tap_text "تحويل PDF إلى Excel"; sleep 6
shot to_excel
tap_text "إغلاق"; sleep 1
adb shell input keyevent KEYCODE_MENU; sleep 2
tap_text "حذف صفحات…"; sleep 2
tap_text "صفحة ٢" || true; tap_text "صفحة 2"; sleep 1
shot delete_pages
tap_text "حذف"; sleep 3
shot pages_deleted
adb shell input keyevent KEYCODE_BACK; sleep 2
tap_text "تجاهل"; sleep 2
# signature
adb shell am start -a android.intent.action.VIEW -d file:///data/local/tmp/sample.pdf -t application/pdf -n $PKG/.EditorActivity; sleep 6
scroll_tools; scroll_tools; tap_text "التوقيع"; sleep 2
adb shell input swipe 300 1000 500 1100 300; adb shell input swipe 500 1100 700 950 300; sleep 1
shot signature_pad
tap_text "موافق"; sleep 2
shot signature_place
tap_text "تثبيت"; sleep 2
shot signature_done
adb shell input keyevent KEYCODE_BACK; sleep 2
tap_text "تجاهل"; sleep 2
echo "=====CRASHES"
crashes
echo "=====ERRORS"
adb logcat -d | grep -E " [EW] (AndroidRuntime|BSM|PdfBox|PDFBox|System.err)" | tail -40
echo "=====DONE"
