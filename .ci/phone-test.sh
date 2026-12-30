#!/usr/bin/env bash
# Runs once the emulator is up. Same checks on every Android version.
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

smoke() {
  # 1. chat screen (reached with the test flag)
  launch_app --ez ci_skip_gate true || { fail "App did not come to the foreground"; shot 01-chat; return 1; }
  if wait_text "Ask Clinora" 48; then :; elif resumed | grep -q com.clinora.app; then
    echo "::notice::App is in front but its text could not be read"
  else fail "Chat screen never appeared"; shot 01-chat; return 1; fi
  shot 01-chat
  # 2. two-line menu: New chat on top, Unload/Load model centred below it
  for _ in 1 2 3; do tap "Menu"; sleep 2; has "New chat" && break; done
  has "New chat" || { fail "Menu did not open"; shot 02-menu-failed; return 1; }
  has "Load model" || has "Unload model" || echo "::warning::model button text not found"
  shot 02-menu
  tap "New chat"; sleep 2; shot 03-new-chat
  tap "+"; sleep 2
  has "Camera" || echo "::warning::attachment menu text not found"
  shot 04-attach-menu
  adb shell input keyevent KEYCODE_BACK; sleep 1
  # 3. normal start: no model folder, so the app opens the folder picker by itself
  launch_app || { fail "App did not come to the foreground"; return 1; }
  for _ in $(seq 12); do picker_open && break; sleep 3; done
  picker_open || { fail "The folder picker did not open by itself"; shot 05-no-picker; return 1; }
  shot 05-folder-picker-auto
  close_picker || { fail "Could not close the folder picker"; return 1; }
  # after the picker is dismissed the app shows its set-up screen, never the chat
  wait_text "Choose your model folder" 12 || { fail "App did not come back after the folder picker"; return 1; }
  shot 06-setup-screen
  return 0
}
# Attach one file of every format and read what the app made of each (debug builds log it as "ClinoraCI").
format_test() {
  [ -d "${FORMATS_DIR:-}" ] || { echo "::notice::no format test files"; return 0; }
  local f list="" log=shots/formats-log.txt
  adb shell mkdir -p /data/local/tmp/fmt; adb shell "run-as com.clinora.app mkdir -p files/ci/formats"
  for f in "$FORMATS_DIR"/*; do adb push "$f" /data/local/tmp/fmt/ >/dev/null; list="$list,/data/data/com.clinora.app/files/ci/formats/$(basename "$f")"; done
  adb shell "run-as com.clinora.app sh -c 'cp /data/local/tmp/fmt/* files/ci/formats/'"; adb shell rm -rf /data/local/tmp/fmt
  adb logcat -c
  launch_app --ez ci_skip_gate true --es ci_attach "${list#,}" || { fail "App did not start for the format test"; return 1; }
  for _ in $(seq 48); do adb logcat -d -v raw -s ClinoraCI | grep -q "^done" && break; sleep 5; done
  adb logcat -d -v raw -s ClinoraCI > "$log"
  shot 07-all-formats-attached
  grep -q "^done" "$log" || { fail "The attachments were never finished"; return 1; }
  local bad=0
  has_img()  { grep -qE "^attached $1 images=[1-9]" "$log" || { fail "$1: no picture was made"; bad=1; }; }
  has_text() { grep -qE "^attached $1 images=[0-9]+ text=[1-9]" "$log" || { fail "$1: no text was read"; bad=1; }; }
  present() { [ -f "$FORMATS_DIR/$1" ]; }
  for n in xray.jpg xray.png xray.webp xray.bmp xray.gif xray.tif xray.dcm; do present $n && has_img $n; done
  if present xray.heic; then
    if [ "$API" -ge 28 ]; then has_img xray.heic; else grep -q "^failed xray.heic" "$log" || { fail "xray.heic: expected a clear refusal on Android 7-8"; bad=1; }; fi
  fi
  present doc-text.pdf   && has_text doc-text.pdf
  present doc-mixed.pdf  && { has_text doc-mixed.pdf; has_img doc-mixed.pdf; }
  present doc-scan.pdf   && { grep -qE "^attached doc-scan.pdf images=3 " "$log" || { fail "doc-scan.pdf: expected 3 page pictures"; bad=1; }; }
  present doc-locked.pdf && { grep -q "^failed doc-locked.pdf: password" "$log" || { fail "doc-locked.pdf: the password request did not appear"; bad=1; }; }
  present note.txt   && has_text note.txt
  present table.csv  && has_text table.csv
  present report.docx && { has_text report.docx; has_img report.docx; }
  grep "^failed" "$log" | grep -vE "doc-locked|xray.heic" && { fail "an attachment failed unexpectedly"; bad=1; }
  [ $bad = 0 ]
}

smoke || { snap failure || true; dump && cp /tmp/ui.xml shots/failure-ui.xml; }
format_test || { snap failure-formats || true; }
snap 99-final || BLANKS=$((BLANKS+1))
[ "$BLANKS" = 0 ] || fail "$BLANKS screenshot(s) were blank"
adb logcat -d -t 1500 > shots/logcat-tail.txt
if adb logcat -d -b crash | grep -q "Process: com.clinora.app"; then
  fail "Clinora crashed"; adb logcat -d -b crash > shots/failure-crash.txt
fi
if [ -z "${ANTHROPIC_API_KEY:-}" ]; then
  echo "AI tester not configured; smoke test only"; exit $STATUS
fi
if [ -n "${MODEL_URL:-}" ] && [ -n "${MMPROJ_URL:-}" ]; then
  adb shell mkdir -p /sdcard/Download/models
  get() { curl -fsSL -H "Authorization: Bearer ${HF_TOKEN:-}" "$1" -o "/tmp/$2" && adb push "/tmp/$2" "/sdcard/Download/models/$2" >/dev/null && rm "/tmp/$2"; }
  get "$MODEL_URL" medgemma-4b-q8.gguf && get "$MMPROJ_URL" mmproj-medgemma.gguf || { echo "::error::Model download failed"; STATUS=1; }
else
  echo "::warning::MODEL_URL / MMPROJ_URL missing: model features cannot be tested"
fi
[ -z "${XRAY_URL:-}" ] || { curl -fsSL "$XRAY_URL" -o /tmp/xray.jpg && adb push /tmp/xray.jpg /sdcard/Download/xray.jpg; } || STATUS=1
printf 'Test patient (fictional): cough for 3 days.\n' > /tmp/note.txt
adb push /tmp/note.txt /sdcard/Download/note.txt
cd tester
PERSONA=malik APP_ID=com.clinora.app BRIEF=briefs/clinora.md MODEL=sonnet DEVICE="Android emulator" \
  LOCALE=en-US GEO=31.5,74.3 BLOCK_HOSTS="" bash scripts/android/run_agent.sh || STATUS=1
cp -r results/. "$ROOT/shots/agent/" 2>/dev/null || { mkdir -p "$ROOT/shots/agent"; cp -r results/. "$ROOT/shots/agent/"; }
exit $STATUS
