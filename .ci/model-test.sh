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
HAVE_XRAY=0
APPDIR=/data/data/$PKG/files
# Reading a picture on the emulator's CPU takes minutes. Done = the busy indicator (Analyzing / Writing answer / ...)
# appeared and then went away. Polls every 30 s, keeps a screenshot every 10 minutes as evidence.
# What the app reports about itself is more reliable than reading the screen while the model keeps the CPU busy.
applog() { adb logcat -d -v raw -s ClinoraCI ClinoraNative ClinoraLlama; }
# $1 = polls of 30 s. Done when the app logs "answer complete". The screen is a second, weaker signal.
wait_answer() {
  local i=0 saw=0 idle=0 quiet=0 slow=0
  for _ in $(seq "$1"); do
    i=$((i+1))
    applog > /tmp/applog.txt
    grep -q "^answer complete" /tmp/applog.txt && return 0
    if grep -q "^answer failed" /tmp/applog.txt; then echo "::error::$(grep '^answer failed' /tmp/applog.txt | tail -1)"; return 1; fi
    if dump; then
      if grep -qE 'text="(Analyzing|Checking image type|Writing answer|Reading part|Images, part)' /tmp/ui.xml; then saw=1; idle=0
      elif [ $saw = 1 ]; then idle=$((idle+1)); fi
      [ $idle -ge 3 ] && grep -q 'text="Download PDF' /tmp/ui.xml && return 0   # older app build without the log lines
    fi
    grep -q "^sending question" /tmp/applog.txt || quiet=$((quiet+1))
    # a picture that is still being read 20 minutes after it started means this emulator is far too slow
    calls=$(grep -c "^generate called.*, [1-9][0-9]* image" /tmp/applog.txt); done_=$(grep -c "^prompt processed.*([1-9][0-9]* image" /tmp/applog.txt)
    if [ "$calls" -gt "$done_" ]; then slow=$((slow+1)); else slow=0; fi
    if [ $slow -ge 40 ]; then echo "::error::reading the picture did not finish within 20 minutes"; grep -E "^(loading|vision|tokenized|picture)" /tmp/applog.txt | tail -6; return 1; fi
    if [ $quiet -ge 10 ] && [ $saw = 0 ]; then echo "::error::the app never started on the question (no log line and no busy indicator)"; return 1; fi
    [ $((i % 20)) = 0 ] && { echo "still working after $((i / 2)) minutes"; grep -E "^(step|generate|prompt|generated|answer|loading|vision|tokenized|picture)" /tmp/applog.txt | tail -5; snap "progress-$((i / 2))min" || true; }
    sleep 30
  done
  return 1
}
ask() { # $1 = the text, spaces written as %s; the phone shell chokes on ( ) & ; | < > $ quotes
  case "$1" in *[\(\)\&\;\|\<\>\$\`\'\"\\]*) fail "The test text has a character the phone shell cannot take: $1"; return 1;; esac
  tap "Ask Clinora"; sleep 1
  adb shell input text "$1"; sleep 1
  tap "Send"
}

# --- put the downloaded model files into the app's private storage (debug build, run-as)
install_models() {
  adb shell mkdir -p /data/local/tmp/clinora
  # the model folder holds exactly the two model files and nothing else
  [ "$(ls -A "$MODELS_DIR" | wc -l)" = 2 ] && [ "$(ls "$MODELS_DIR"/*.gguf | wc -l)" = 2 ] || { fail "The model folder must hold exactly two .gguf files"; return 1; }
  for f in "$MODELS_DIR"/*.gguf; do adb push "$f" /data/local/tmp/clinora/ >/dev/null || return 1; done
  adb shell "run-as $PKG mkdir -p files/models files/ci"
  adb shell "run-as $PKG sh -c 'cp /data/local/tmp/clinora/*.gguf files/models/'" || return 1
  [ "$(adb shell "run-as $PKG ls files/models" | tr -d '\r' | wc -l)" = 2 ] || { fail "The app folder does not hold exactly two files"; return 1; }
  adb shell rm -rf /data/local/tmp/clinora
  # test radiographs (every .jpg in XRAY_DIR)
  local n=0 f
  for f in "${XRAY_DIR:-/nonexistent}"/*.jpg; do
    [ -f "$f" ] || continue
    [ $n = 1 ] && break   # one radiograph is enough: every picture costs minutes on a CPU
    n=$((n+1)); HAVE_XRAY=1
    adb push "$f" /data/local/tmp/xray$n.jpg >/dev/null
    adb shell "run-as $PKG sh -c 'cp /data/local/tmp/xray$n.jpg files/ci/xray$n.jpg'"; adb shell rm -f /data/local/tmp/xray$n.jpg
  done
  adb shell "run-as $PKG sh -c \"printf 'Patient (fictional): 54 years old, cough for three days, no fever.\n' > files/ci/note.txt\""
  adb shell "run-as $PKG ls -l files/models files/ci"
}

model_test() {
  # the test build uses AVX2 on x86 (see CMakeLists). Without it reading a picture takes hours, so stop early and say why.
  local flags; flags=$(adb shell "grep -m1 '^flags' /proc/cpuinfo" | tr -d '\r')
  echo "emulator CPU flags: $(echo "$flags" | grep -oE ' (sse4_2|avx|avx2|fma|f16c|bmi2)( |$)' | tr -d '\n')"
  echo "$flags" | grep -qw avx2 || { fail "The emulator CPU has no AVX2. The test build needs it (reading a picture would take hours without it)"; return 1; }
  echo "model-test.sh version 29 (AVX2 check, picture watchdog)"
  install_models || { fail "Could not copy the model files into the app"; return 1; }
  # 1. connect the folder (test hook) and wait until the model is loaded
  adb logcat -c
  launch_app --es ci_model_dir "$APPDIR/models" --ei ci_max_new 160 || { fail "App did not come to the foreground"; return 1; }
  wait_text "MedGemma 1 4B" 120 || { fail "The model was not loaded. The gate or the loader refused the files"; shot 01-model-not-loaded; dump && cp /tmp/ui.xml shots/failure-ui.xml; return 1; }
  shot 01-model-connected
  # 2. text question
  ask "Define%shypertension%sin%sone%ssentence."
  sleep 2; shot 02-question-typed
  for _ in $(seq 12); do applog | grep -q "^sending question" && break; has "Define hypertension" && break; sleep 5; done
  applog | grep -q "^sending question" || has "Define hypertension" || { fail "The question was not sent (no log line, no message bubble)"; shot 03-not-sent; return 1; }
  sleep 20; shot 03-analyzing
  wait_answer 80 || { fail "No answer within 40 minutes"; shot 04-no-answer; applog > shots/app-log-failure.txt; return 1; }
  applog > shots/native-log-question1.txt; echo "--- app and native log of the first answer"; grep -E "^(step|generate|prompt|generated|answer)" shots/native-log-question1.txt | tail -8
  sleep 3; dump; grep -qE 'text="(Failed|No answer)' /tmp/ui.xml && { fail "The app reported an error instead of an answer"; shot 04-error; return 1; }
  shot 04-answer
  # 3. restart: chat history is kept and the model reconnects
  ATT="$APPDIR/ci/note.txt"
  if [ "$HAVE_XRAY" = 1 ]; then for f in $(adb shell "run-as $PKG ls files/ci" | tr -d '\r' | grep '^xray'); do ATT="$APPDIR/ci/$f,$ATT"; done; fi
  adb logcat -c
  PROMPT=$(printf '%s' "Write a short report for the attached files in under 100 words." | base64 | tr -d '\n')
  launch_app --es ci_model_dir "$APPDIR/models" --ei ci_max_new 200 --es ci_attach "$ATT" --es ci_prompt_b64 "$PROMPT" || { fail "App did not restart"; return 1; }
  wait_text "MedGemma 1 4B" 120 || { fail "The model did not reload after a restart"; return 1; }
  tap "Menu"; sleep 2
  has "Define" && echo "history entry found" || echo "::warning::chat history entry not found in the menu"
  shot 05-history
  adb shell input keyevent KEYCODE_BACK; sleep 1
  # 4. attachments (image and text file) in one question
  # the app logs every attachment it read (debug builds), which is more reliable than finding a chip on a small screen
  for _ in $(seq 36); do adb logcat -d -v raw -s ClinoraCI | grep -q "^done" && break; sleep 5; done
  adb logcat -d -v raw -s ClinoraCI > shots/attach-log.txt
  grep -q "^attached note.txt" shots/attach-log.txt || { fail "note.txt was not attached"; return 1; }
  if [ "$HAVE_XRAY" = 1 ]; then grep -qE "^attached xray1.jpg images=[1-9]" shots/attach-log.txt || { fail "the radiograph was not attached"; return 1; }; fi
  shot 06-attachments
  # the app sends the report request itself (debug hook): nothing is typed, so no shell quoting can break it
  for _ in $(seq 18); do applog | grep -q "^sending question" && break; sleep 5; done
  if ! applog | grep -q "^sending question"; then
    # the app did not send it (an older app build, or the hook never fired): type it, as for the first question
    echo "::warning::the app did not send the report request by itself. Typing it instead"
    applog | grep -E "ClinoraCI|autosend" | tail -5; applog > shots/app-log-no-autosend.txt
    ask "Write%sa%sshort%sreport%sfor%sthe%sattached%sfiles%sin%sunder%s100%swords."
    for _ in $(seq 12); do applog | grep -q "^sending question" && break; sleep 5; done
    applog | grep -q "^sending question" || { fail "The report request could not be sent"; shot 08-not-sent; return 1; }
  fi
  shot 07-report-sent
  wait_answer 240 || { fail "No report within 2 hours"; shot 08-no-report; applog > shots/app-log-failure.txt; return 1; }
  sleep 3; dump; grep -qE 'text="(Failed|No answer)' /tmp/ui.xml && { fail "The app reported an error instead of a report"; shot 08-error; return 1; }
  shot 08-report
  if [ "$HAVE_XRAY" = 1 ]; then
    if grep -q "Findings" /tmp/ui.xml && grep -q "Impression" /tmp/ui.xml; then echo "radiology headings present"
    else echo "::warning::the report has no Findings/Impression headings (the model may not have judged the image to be radiology)"; fi
  else echo "::notice::no test radiographs found: radiology report not tested"; fi
  return 0
}

[ -d "${MODELS_DIR:-}" ] || { fail "MODELS_DIR missing"; exit 1; }
model_test || { snap failure || true; dump && cp /tmp/ui.xml shots/failure-ui.xml; }
snap 99-final || BLANKS=$((BLANKS+1))
[ "$BLANKS" = 0 ] || fail "$BLANKS screenshot(s) were blank"
adb logcat -d -t 3000 > shots/logcat-tail.txt
applog > shots/native-log.txt; echo "--- native log (speed of the model on this emulator)"; tail -25 shots/native-log.txt
if adb logcat -d -b crash | grep -q "Process: com.clinora.app"; then
  fail "Clinora crashed"; adb logcat -d -b crash > shots/failure-crash.txt
fi
exit $STATUS
