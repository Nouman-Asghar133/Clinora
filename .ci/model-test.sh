#!/usr/bin/env bash
# Model test: runs the real MedGemma 1 4B (4-bit) + mmproj (8-bit) inside the emulator.
set -uo pipefail
ROOT=$PWD; mkdir -p "$ROOT/shots"; STATUS=0; BLANKS=0
fail() { echo "::error::$1"; STATUS=1; }

# old emulators often show "offline": restart adb until the device answers
for _ in $(seq 60); do
  [ "$(adb get-state 2>/dev/null | tr -d '\r')" = device ] && break
  adb reconnect offline >/dev/null 2>&1; adb kill-server >/dev/null 2>&1; adb start-server >/dev/null 2>&1
  sleep 5
done
# boot_completed can come before the package manager is ready
for _ in $(seq 60); do
  [ "$(adb shell getprop sys.boot_completed | tr -d '\r')" = 1 ] && adb shell pm path android >/dev/null 2>&1 && break
  sleep 5
done
API=$(adb shell getprop ro.build.version.sdk | tr -d '\r')
adb logcat -c
adb shell settings put global hide_error_dialogs 1
adb shell input keyevent KEYCODE_WAKEUP
adb shell svc power stayon true
adb shell settings put system screen_off_timeout 1800000
adb shell wm dismiss-keyguard
adb install -r tester/app.apk || { sleep 30; adb install -r tester/app.apk; } || { fail "Could not install the app"; exit 1; }
# marker for the workflow: emulator booted and the app is installed (a screenshot name is not a safe signal)
echo "api $API" > shots/started.txt

# --- helpers
HAVE_PIL=1
python3 -c "import PIL" 2>/dev/null || { HAVE_PIL=0; echo "::notice::Pillow missing, blank-screenshot check skipped"; }
looks_real() { [ $HAVE_PIL = 0 ] && return 0; python3 -c "import sys;from PIL import Image,ImageStat;sys.exit(0 if max(ImageStat.Stat(Image.open(sys.argv[1]).convert('L')).stddev)>3 else 1)" "$1"; }
# some emulators return a black frame while the screen is asleep: wake and retry
snap() {
  for _ in 1 2 3 4 5; do
    adb exec-out screencap -p > "shots/$1.png"
    looks_real "shots/$1.png" && return 0
    adb shell input keyevent KEYCODE_WAKEUP; adb shell wm dismiss-keyguard; sleep 5
  done
  echo "::warning::$1 is blank"; return 1
}
shot() { snap "$1" || BLANKS=$((BLANKS+1)); }
dump() {
  for _ in 1 2 3; do
    adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 && adb pull /sdcard/ui.xml /tmp/ui.xml >/dev/null 2>&1 && return 0
    sleep 3
  done
  return 1
}
has() { dump && grep -q "text=\"$1" /tmp/ui.xml; }
tap() { dump || return 1; set -- $(python3 .ci/tap.py "$1"); [ $# -eq 2 ] && adb shell input tap "$1" "$2"; }
resumed() { adb shell dumpsys activity activities | grep -i resumed; }
picker_open() { resumed | grep -qi documentsui; }
# --ez ci_skip_gate true (debug builds only) opens the chat screen without a model folder
# start the app and wait until Clinora (or the folder picker it opens) is in front; retry up to 3 times
launch_app() {
  for _ in 1 2 3; do
    adb shell am force-stop com.clinora.app
    adb shell am start -W -n com.clinora.app/.MainActivity "$@" >/dev/null 2>&1
    for _ in $(seq 10); do
      resumed | grep -qE "com.clinora.app|documentsui" && { sleep 3; return 0; }
      sleep 3
    done
  done
  return 1
}
wait_text() { for _ in $(seq "$2"); do has "$1" && return 0; sleep 5; done; return 1; }
# the app reopens the picker by itself a few times, so keep pressing Back until it stays closed
close_picker() {
  local idle=0
  for _ in $(seq 24); do
    if picker_open; then adb shell input keyevent KEYCODE_BACK; idle=0; sleep 3
    else idle=$((idle+1)); [ $idle -ge 2 ] && return 0; sleep 4; fi
  done
  return 1
}


PKG=com.clinora.app
APPDIR=/data/data/$PKG/files
# the 4 largest steps can take many minutes on an emulator CPU
# done when the busy indicator (Analyzing / Writing answer / ...) has appeared and then gone
wait_answer() {
  local saw=0 idle=0
  for _ in $(seq "$1"); do
    dump
    if grep -qE 'text="(Analyzing|Checking image type|Writing answer|Reading part|Images, part)' /tmp/ui.xml; then saw=1; idle=0
    elif [ $saw = 1 ]; then idle=$((idle+1)); fi
    [ $idle -ge 2 ] && return 0
    sleep 10
  done
  return 1
}
ask() { # $1 = text without spaces problems (use %s for spaces)
  tap "Ask Clinora"; sleep 1
  adb shell input text "$1"; sleep 1
  tap "Send"
}

# --- put the downloaded model files into the app's private storage (debug build, run-as)
install_models() {
  adb shell mkdir -p /data/local/tmp/clinora
  for f in "$MODELS_DIR"/*.gguf; do adb push "$f" /data/local/tmp/clinora/ >/dev/null || return 1; done
  adb shell "run-as $PKG mkdir -p files/models files/ci"
  adb shell "run-as $PKG sh -c 'cp /data/local/tmp/clinora/*.gguf files/models/'" || return 1
  adb shell rm -rf /data/local/tmp/clinora
  if [ -n "${XRAY_FILE:-}" ] && [ -f "$XRAY_FILE" ]; then
    adb push "$XRAY_FILE" /data/local/tmp/xray.jpg >/dev/null
    adb shell "run-as $PKG sh -c 'cp /data/local/tmp/xray.jpg files/ci/xray.jpg'"; adb shell rm -f /data/local/tmp/xray.jpg
  fi
  adb shell "run-as $PKG sh -c \"printf 'Patient (fictional): 54 years old, cough for three days, no fever.\n' > files/ci/note.txt\""
  adb shell "run-as $PKG ls -l files/models files/ci"
}

model_test() {
  install_models || { fail "Could not copy the model files into the app"; return 1; }
  # 1. connect the folder (test hook) and wait until the model is loaded
  launch_app --es ci_model_dir "$APPDIR/models" || { fail "App did not come to the foreground"; return 1; }
  wait_text "MedGemma 1 4B" 120 || { fail "The model was not loaded. The gate or the loader refused the files"; shot 01-model-not-loaded; dump && cp /tmp/ui.xml shots/failure-ui.xml; return 1; }
  shot 01-model-connected
  # 2. text question
  ask "Define%shypertension%sin%sone%ssentence."
  sleep 2; shot 02-question-typed
  sleep 30; shot 03-analyzing
  wait_answer 180 || { fail "No answer within 30 minutes"; shot 04-no-answer; return 1; }
  dump; grep -qE 'text="(Failed|No answer)' /tmp/ui.xml && { fail "The app reported an error instead of an answer"; shot 04-error; return 1; }
  has "Download PDF" || { fail "No answer was shown"; shot 04-no-answer; return 1; }
  shot 04-answer
  # 3. restart: chat history is kept and the model reconnects
  if [ -f "${XRAY_FILE:-/nonexistent}" ]; then ATT="$APPDIR/ci/xray.jpg,$APPDIR/ci/note.txt"; else ATT="$APPDIR/ci/note.txt"; fi
  launch_app --es ci_model_dir "$APPDIR/models" --es ci_attach "$ATT" || { fail "App did not restart"; return 1; }
  wait_text "MedGemma 1 4B" 120 || { fail "The model did not reload after a restart"; return 1; }
  tap "Menu"; sleep 2
  has "Define" && echo "history entry found" || echo "::warning::chat history entry not found in the menu"
  shot 05-history
  adb shell input keyevent KEYCODE_BACK; sleep 1
  # 4. attachments (image and text file) in one question
  wait_text "note.txt" 12 || echo "::warning::attachment chip not found"
  shot 06-attachments
  ask "Write%sa%sshort%sreport%sfor%sthe%sattached%sfiles."
  sleep 2; shot 07-report-typed
  wait_answer 270 || { fail "No report within 45 minutes"; shot 08-no-report; return 1; }
  dump; grep -qE 'text="(Failed|No answer)' /tmp/ui.xml && { fail "The app reported an error instead of a report"; shot 08-error; return 1; }
  shot 08-report
  if [ -f "${XRAY_FILE:-/nonexistent}" ]; then
    if grep -q "Findings" /tmp/ui.xml && grep -q "Impression" /tmp/ui.xml; then echo "radiology headings present"
    else echo "::warning::the report has no Findings/Impression headings (the model may not have judged the image to be radiology)"; fi
  else echo "::notice::no XRAY_URL secret: radiology report not tested"; fi
  return 0
}

[ -d "${MODELS_DIR:-}" ] || { fail "MODELS_DIR missing"; exit 1; }
model_test || { snap failure || true; dump && cp /tmp/ui.xml shots/failure-ui.xml; }
snap 99-final || BLANKS=$((BLANKS+1))
[ "$BLANKS" = 0 ] || fail "$BLANKS screenshot(s) were blank"
adb logcat -d -t 3000 > shots/logcat-tail.txt
if adb logcat -d -b crash | grep -q "Process: com.clinora.app"; then
  fail "Clinora crashed"; adb logcat -d -b crash > shots/failure-crash.txt
fi
exit $STATUS
