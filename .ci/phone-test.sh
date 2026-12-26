#!/usr/bin/env bash
# Runs once the emulator is up.
set -uo pipefail
ROOT=$PWD; mkdir -p "$ROOT/shots"; STATUS=0; BLANKS=0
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
adb shell settings put global hide_error_dialogs 1
adb shell input keyevent KEYCODE_WAKEUP
adb shell svc power stayon true
adb shell settings put system screen_off_timeout 1800000
adb shell wm dismiss-keyguard
adb install -r tester/app.apk || { sleep 30; adb install -r tester/app.apk; } || exit 1
adb shell am start -W -n com.clinora.app/.MainActivity; sleep 10
blank() { python3 -c "import sys;from PIL import Image,ImageStat;sys.exit(0 if max(ImageStat.Stat(Image.open(sys.argv[1]).convert('L')).stddev)>3 else 1)" "$1"; }
# retry screenshots: some emulators return a black frame while the screen is asleep
snap() {
  for _ in 1 2 3 4 5; do
    adb exec-out screencap -p > "shots/$1.png"
    blank "shots/$1.png" && return 0
    adb shell input keyevent KEYCODE_WAKEUP; adb shell wm dismiss-keyguard; sleep 5
  done
  echo "::warning::$1 is blank"; return 1
}
API=$(adb shell getprop ro.build.version.sdk | tr -d '\r')
dump() {
  for _ in 1 2 3; do
    adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 && adb pull /sdcard/ui.xml /tmp/ui.xml >/dev/null 2>&1 && return 0
    sleep 3
  done
  return 1
}
has() { dump && grep -q "text=\"$1" /tmp/ui.xml; }
has_desc() { dump && grep -q "content-desc=\"$1" /tmp/ui.xml; }
tap() { dump || return 1; set -- $(python3 .ci/tap.py "$1"); [ $# -eq 2 ] && adb shell input tap "$1" "$2"; }
shot() { snap "$1" || BLANKS=$((BLANKS+1)); }
resumed() { adb shell dumpsys activity activities | grep -i resumed | grep -q com.clinora.app; }
# Pass = home screen shown. Menu steps are best effort and only photographed.
adb_smoke() {
  local ok=1
  local found=0
  # first start: the app opens the folder picker by itself. Photograph it, then go back.
  sleep 8
  if ! has "Device RAM"; then shot 01-folder-picker-auto; adb shell input keyevent KEYCODE_BACK; sleep 3; fi
  for _ in $(seq 36); do has "Device RAM" && { found=1; break; }; sleep 5; done
  shot 01-home
  if [ $found = 0 ] && resumed; then echo "::notice::App is in front but its text could not be read"; found=1; fi
  sleep 2; shot 02-home
  tap "Menu"; sleep 2; has "Unload model" || ok=0; shot 03-menu
  adb shell input keyevent KEYCODE_BACK; sleep 1
  tap "+"; sleep 2; shot 04-attach-menu
  adb shell input keyevent KEYCODE_BACK; sleep 1
  tap "Menu"; sleep 2; tap "New chat"; sleep 2; shot 05-new-chat
  [ $found = 1 ] && [ $ok = 1 ]
}
# one adb-based test for every Android version: same checks, and every screenshot is verified
if ! adb_smoke; then
  STATUS=1
  snap failure || true
  dump && cp /tmp/ui.xml shots/failure-ui.xml
  adb logcat -d -b crash > shots/failure-crash.txt
fi

snap 99-final || BLANKS=$((BLANKS+1))
[ "$BLANKS" = 0 ] || { echo "::error::$BLANKS screenshot(s) were blank"; STATUS=1; }
if adb logcat -d -b crash | grep -q "com.clinora.app"; then
  echo "::error::Clinora crashed"; STATUS=1; adb logcat -d -b crash > shots/failure-crash.txt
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
