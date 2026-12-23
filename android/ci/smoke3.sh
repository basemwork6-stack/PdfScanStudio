#!/bin/bash
# Emulator test of the picture tools behind the camera: smart eraser, counting, signature, old photographs.
set -x
. ./lib.sh
start
adb shell pm grant $PKG android.permission.CAMERA
for f in count_photo.jpg sign_photo.jpg old_photo.jpg english.png exam.jpg; do adb push $f /data/local/tmp/$f; adb shell chmod 644 /data/local/tmp/$f; done
pic() { adb shell am start -S -n $PKG/.MainActivity --es bsm_camera $1 --es bsm_test_image /data/local/tmp/$2; sleep ${3:-10}; }
leave() { adb shell input keyevent KEYCODE_BACK; sleep 2; tap_text "تجاهل"; sleep 1; }
# things on a table, one added and one taken away by hand
pic count count_photo.jpg 14
shot count
adb shell input tap $((W/2)) $((H*45/100)); sleep 2
shot count_tapped
tap_text "حفظ"; sleep 5
shot count_saved
# signature
pic sign sign_photo.jpg 12
shot sign
tap_text "أسود"; sleep 4
shot sign_black
tap_text "حفظ كتوقيعي"; sleep 1
shot sign_kept
# smart eraser: by brush without the model, by pen colour, by words
pic erase english.png 10
shot erase
adb shell input swipe $((W/4)) $((H*40/100)) $((W*3/4)) $((H*40/100)) 700; sleep 2
shot erase_painted
tap_text "محو"; sleep 2
tap_text "الوضع السريع"; sleep 8
shot erase_done
tap_text "نص"; sleep 3
tap_text "تنزيل"
for i in $(seq 24); do sleep 5; adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; adb shell grep -c "تحديد الكل" /sdcard/ui.xml | grep -q "^[1-9]" && break; done
shot erase_words
tap_text "تحديد الكل"; sleep 1
tap_text "محو"; sleep 10
shot erase_words_done
tap_text "حفظ"; sleep 2
shot erase_save
tap_text "ملف PDF"; sleep 6
shot erase_saved
pic erase exam.jpg 10
tap_text "كتابة يدوية"; sleep 2
tap_text "محو"; sleep 20
shot erase_pen
# old photograph: repaired, then coloured with the downloaded model
pic restore old_photo.jpg 20
shot restore
tap_text "تلوين"; sleep 3
shot colour_ask
tap_text "تنزيل"
for i in $(seq 30); do sleep 4; adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; adb shell grep -c "فرشاة الخدوش" /sdcard/ui.xml | grep -q "^[1-9]" && break; done
sleep 6
shot colour_done
adb shell settings put system font_scale 1.6; sleep 5
shot restore_bigfont
adb shell settings put system font_scale 1.0; sleep 3
leave
# the camera itself: modes, all features
adb shell am start -S -n $PKG/.MainActivity --es bsm_camera erase; sleep 8
shot camera_erase
tap_text "كل المميزات"; sleep 3
shot camera_all
tap_text "العدّ"; sleep 4
shot camera_count
tap_text "كل المميزات"; sleep 3
tap_text "التوقيع"; sleep 4
shot camera_sign
finish
