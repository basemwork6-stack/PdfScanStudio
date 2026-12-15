#!/bin/bash
# Converts the sample PDFs on the emulator and prints the results (base64) and the log into the job log.
set -x
PKG=com.bsm.scanner
sleep 30
adb install -r BSM-scanner-x86_64.apk
adb shell mkdir -p /data/local/tmp/conv
for f in conv/*.pdf; do adb push "$f" /data/local/tmp/conv/; done
adb shell chmod -R 755 /data/local/tmp/conv; adb shell chmod 644 '/data/local/tmp/conv/*'
adb logcat -c
adb shell am start -n $PKG/.MainActivity --es bsm_selftest /data/local/tmp/conv/
D=/sdcard/Android/data/$PKG/files/selftest
for i in $(seq 1 200); do adb shell ls $D/DONE >/dev/null 2>&1 && break; sleep 5; done
mkdir -p out && adb pull $D out/ 
ls -la out/selftest
set +x
cat out/selftest/log.txt
echo; for f in out/selftest/*.docx out/selftest/*.xlsx out/selftest/*.pptx; do
  echo "=====FILE $(basename $f) BEGIN"; base64 -w 0 "$f" | fold -w 3000 | sed "s/^/B64 /"; echo; echo "=====FILE $(basename $f) END"
done
set -x
adb logcat -d | grep -E "AndroidRuntime|BSM|tess" | tail -80
