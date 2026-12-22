#!/bin/bash
# Helpers of the emulator tests: screenshots printed as base64 between markers, taps by text, crash report.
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
print("NOT FOUND:",t, "| texts:", [a for a in re.findall(r' text="([^"]+)"',x)][:40]); sys.exit(1)
PY
  local found=$?
  sleep 2
  return $found
}
crashes() { timeout 60 adb logcat -d -b crash | tail -60 || true; }

# an editor tool, wherever it is in the scrolling row of tools
tap_tool() {
  for way in on on on on on back back back back back back; do
    tap_text "$1" && return
    scroll_tools $way
  done
  echo "NO TOOL $1"
}
finish() {
  echo "=====CRASHES"
  crashes
  echo "=====ERRORS"
  adb logcat -d | grep -E " [EW] (AndroidRuntime|BSM|PdfBox|PDFBox|System.err)" | tail -40
  echo "=====DONE"
}
start() {
  adb shell settings put global hide_error_dialogs 1
  adb shell settings put global anr_show_background 0
  sleep 40
  adb install -r BSM-scanner-x86_64.apk
  adb logcat -c
  adb shell am start -n $PKG/.MainActivity; sleep 6
  if [ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" -lt 29 ]; then
    # old Android: the app asks for the storage permission first
    shot storage_ask
    tap_text ALLOW || tap_text Allow; sleep 2
    adb shell dumpsys package $PKG | grep "WRITE_EXTERNAL_STORAGE: granted"
  fi
  shot lang
  tap_text "العربية"; sleep 3
  shot home_ar
  adb push sample.pdf /data/local/tmp/sample.pdf
  adb shell chmod 644 /data/local/tmp/sample.pdf
  read W H <<< $(adb shell wm size | tail -1 | sed 's/.*: //; s/x/ /' | tr -d '\r')
}
