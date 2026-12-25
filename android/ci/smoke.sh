#!/bin/bash
# End-to-end test on an emulator: editor, home, camera, conversions, signature.
set -x
. ./lib.sh
start
# editor
adb shell am start -a android.intent.action.VIEW -d file:///data/local/tmp/sample.pdf -t application/pdf -n $PKG/.EditorActivity
sleep 6
shot editor
# full screen reading + double-tap / pinch zoom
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
tap_tool "تغطية"; sleep 1
adb shell input swipe 300 900 800 900 600; sleep 1
shot brush
tap_tool "نص"; sleep 1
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
tap_tool "إزالة ذكية"; sleep 1
adb shell input swipe 500 1300 700 1300 500; sleep 1
shot ai_mask
tap_text "إزالة"; sleep 2
shot ai_prompt
tap_text "الوضع السريع"; sleep 8
shot ai_done
tap_tool "نسخ نص"; sleep 1
adb shell input swipe 200 820 950 1500 900; sleep 3
shot copy_text
tap_text "نسخ"; sleep 1
tap_tool "نص"; sleep 1
tap_text "لصق نص"; sleep 2
shot pasted
tap_tool "قص"; sleep 2
shot crop
tap_text "إلغاء"; sleep 1
tap_tool "الصفحات"; sleep 3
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
# the name and version in the header with large letters
adb shell settings put system font_scale 1.3; sleep 4
shot home_bigfont
adb shell settings put system font_scale 1.0; sleep 4
tap_text "دمج"; sleep 3
shot merge
adb shell input keyevent KEYCODE_BACK; sleep 2
tap_text "الأدوات"; sleep 2
shot tools
adb shell input swipe 200 330 900 330 300; sleep 1
tap_text "التحرير"; sleep 2
shot tools_edit
adb shell input swipe 500 1400 500 700 400; sleep 1   # lower down on small screens
tap_text "توضيح الصور"; sleep 3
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
adb shell input keyevent KEYCODE_BACK; sleep 1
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
tap_tool "التوقيع"; sleep 2
adb shell input swipe 300 1000 500 1100 300; adb shell input swipe 500 1100 700 950 300; sleep 1
shot signature_pad
tap_text "موافق"; sleep 2
shot signature_place
tap_text "تثبيت"; sleep 2
shot signature_done
adb shell input keyevent KEYCODE_BACK; sleep 2
tap_text "تجاهل"; sleep 2
finish
