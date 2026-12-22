#!/bin/bash
# Emulator test of the Office editor, the page tools and the camera modes.
set -x
. ./lib.sh
start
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
# tools of the page editor
adb shell am start -a android.intent.action.VIEW -d file:///data/local/tmp/sample.pdf -t application/pdf -n $PKG/.EditorActivity --es action edit_text; sleep 8
shot edit_text_lines
L=$(adb logcat -d -s BSMTEST:I | grep "line " | tail -1 | sed 's/.*line //' | tr -d '\r'); echo "line at: $L"
[ -n "$L" ] && adb shell input tap $L; sleep 3
shot edit_text_open
adb shell input keyevent KEYCODE_MOVE_END; adb shell input text "Hello"; sleep 1
tap_text "تم"; sleep 2
shot edit_text_done
tap_tool "فسيفساء"; sleep 1
adb shell input swipe $((W/3)) $((H*2/5)) $((W*2/3)) $((H*2/5)) 600; sleep 3
shot mosaic
tap_tool "ختم"; sleep 2
shot stamp_dialog
tap_text "موافق"; sleep 2
shot stamp_place
tap_text "تثبيت"; sleep 2
tap_text "حفظ"; sleep 4; tap_text "SAVE"; sleep 6
shot tools_saved
adb shell input keyevent KEYCODE_BACK; sleep 1; adb shell input keyevent KEYCODE_BACK; sleep 2; tap_text "تجاهل"; sleep 1
# camera modes, with a picture in place of the camera's
adb shell pm grant $PKG android.permission.CAMERA
for f in exam.jpg english.png paper_photo.jpg; do adb push $f /data/local/tmp/$f; adb shell chmod 644 /data/local/tmp/$f; done
# the outline of the paper on the camera picture
adb shell am start -S -n $PKG/.MainActivity --es bsm_camera doc --ez bsm_test_outline true --es bsm_test_image /data/local/tmp/paper_photo.jpg; sleep 8
shot scan_outline
# a photographed sheet under a shadow becomes a scanned page: the way there (slowed down), looks, the corners, the views
adb shell settings put global animator_duration_scale 10
adb shell am start -S -n $PKG/.MainActivity --es bsm_camera doc --es bsm_test_image /data/local/tmp/paper_photo.jpg; sleep 8
for i in 1 2 3 4 5; do shot scan_way_$i; sleep 1; done
adb shell settings put global animator_duration_scale 1
sleep 25
shot scan_magic
tap_text "المقارنة"; sleep 3
shot scan_compare
tap_text "الصورة قبل المسح"; sleep 2
tap_text "أبيض وأسود"; sleep 15
shot scan_bw
tap_text "الأصل"; sleep 8
shot scan_original
tap_text "قص"; sleep 8
shot scan_corners
adb shell input swipe $((W*85/100)) $((H*25/100)) $((W*70/100)) $((H*32/100)) 900; sleep 1
shot scan_corners_moved
tap_text "تطبيق"; sleep 10
shot scan_cut_by_hand
tap_text "بدون ظل"; sleep 15
shot scan_no_shadow
tap_text "صفحة واحدة / كل الصفحات"; sleep 5
shot scan_grid
tap_text "صفحة واحدة / كل الصفحات"; sleep 3
tap_text "حفظ"; sleep 3
shot scan_save
adb shell input keyevent KEYCODE_BACK; sleep 1
adb shell input keyevent KEYCODE_BACK; sleep 2; tap_text "تجاهل"; sleep 2
# a bent sheet becomes flat, also when its corners are put by hand
adb push bent_photo.jpg /data/local/tmp/bent_photo.jpg; adb shell chmod 644 /data/local/tmp/bent_photo.jpg
adb shell am start -S -n $PKG/.MainActivity --es bsm_camera doc --es bsm_test_image /data/local/tmp/bent_photo.jpg; sleep 35
shot bent_flat
tap_text "المقارنة"; sleep 3
shot bent_compare
tap_text "المقارنة"; sleep 2
tap_text "قص"; sleep 10
shot bent_corners
tap_text "تطبيق"; sleep 20
shot bent_by_hand
# one corner moved by hand: its edges bend with it; large letters do not break the buttons
adb shell settings put system font_scale 1.6; sleep 6
tap_text "قص"; sleep 10
shot bent_large
adb shell input swipe $((W*9/100)) $((H*18/100)) $((W*20/100)) $((H*24/100)) 900; sleep 2
shot bent_moved
tap_text "تطبيق"; sleep 20
shot bent_moved_page
adb shell settings put system font_scale 1.0; sleep 4
adb shell input keyevent KEYCODE_BACK; sleep 2; tap_text "تجاهل"; sleep 2
adb logcat -d | grep -E "BSM +:.*(unwarp|scan)" | tail -5
# a card that lies askew, with a finger on it: cut out, evenly lit and sharp, on one sheet; corners by hand
for f in card_photo.jpg passport_photo.jpg; do adb push $f /data/local/tmp/$f; adb shell chmod 644 /data/local/tmp/$f; done
adb shell am start -S -n $PKG/.MainActivity --es bsm_camera id --es bsm_test_image /data/local/tmp/card_photo.jpg; sleep 15
shot card_front
tap_text "تخطي"; sleep 12
shot card_sheet
tap_text "الصفحة التالية"
adb shell input tap $((W/2)) $((H*30/100)); sleep 6
shot card_large
adb shell input keyevent KEYCODE_BACK; sleep 2
tap_text "أبيض وأسود"; sleep 12
shot card_bw
tap_text "تدوير"; sleep 12
shot card_turned
tap_text "قص"; sleep 6
shot card_corners
tap_text "تطبيق"; sleep 12
shot card_by_hand
adb shell input keyevent KEYCODE_BACK; sleep 2; tap_text "تجاهل"; sleep 2
# the data page of an open passport
adb shell am start -S -n $PKG/.MainActivity --es bsm_camera id --ei option 4 --es bsm_test_image /data/local/tmp/passport_photo.jpg; sleep 25
shot passport_sheet
adb shell input keyevent KEYCODE_BACK; sleep 2; tap_text "تجاهل"; sleep 2
# no card to be seen: the corners are asked for
adb shell am start -S -n $PKG/.MainActivity --es bsm_camera id --es bsm_test_image /data/local/tmp/english.png; sleep 12
shot card_unclear
adb shell input keyevent KEYCODE_BACK; sleep 2
adb shell am start -S -n $PKG/.MainActivity --es bsm_camera id --ei option 4; sleep 6
shot camera_passport
tap_text "خطوط الشبكة"; sleep 1
adb shell am start -S -n $PKG/.MainActivity --es bsm_camera id --ei option 5; sleep 6
shot camera_certificate
tap_text "ورقة امتحان"; sleep 2
shot camera_exam
adb shell input keyevent KEYCODE_BACK; sleep 2
adb shell am start -S -n $PKG/.MainActivity --es bsm_camera exam --ei option 2 --es bsm_test_image /data/local/tmp/exam.jpg; sleep 25
tap_text "✓ 1"; sleep 5
shot exam_clean
adb shell input keyevent KEYCODE_BACK; sleep 2; tap_text "تجاهل"; sleep 2
adb shell am start -S -n $PKG/.MainActivity --es bsm_camera translate --es bsm_test_image /data/local/tmp/english.png; sleep 8
shot translate_start
tap_text "تنزيل"
for i in $(seq 12); do sleep 5; tap_text "تنزيل" && break; done
shot translate_download
for i in $(seq 24); do sleep 5; adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; adb shell grep -c "الأصل" /sdcard/ui.xml | grep -q "^[1-9]" && break; done
shot translate_done
# format conversion: the photographed page as PDF, then as Word (the reading files are there by now)
adb shell am start -S -n $PKG/.MainActivity --es bsm_camera convert --ei option 1 --es bsm_test_image /data/local/tmp/english.png; sleep 12
shot convert_mode
tap_text "✓ 1"; sleep 8
shot convert_pdf
adb shell am start -S -n $PKG/.MainActivity --es bsm_camera word --es bsm_test_image /data/local/tmp/english.png; sleep 12
tap_text "✓ 1"
for i in $(seq 24); do sleep 5; adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; adb shell grep -c "docx" /sdcard/ui.xml | grep -q "^[1-9]" && break; done
shot convert_word
tap_text "فتح"; sleep 12
shot convert_word_open
finish
