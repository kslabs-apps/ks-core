#!/usr/bin/env bash
# The playback device gate (specs/playback-contract.md, "Device gate before a tag"), scripted:
# the exit code is the verdict and the logs are kept in <out>.
#   tools/playback-device-gate.sh mac     <fixtures> <libVLC folder> <out>      the real macOS video layer in a real window
#   tools/playback-device-gate.sh android <fixtures> <adb serial> <out> [apk]   the Pixel (or any phone): idle wake-ups, call, countdown, Picture-in-Picture, screen off
#   tools/playback-device-gate.sh tv      <fixtures> <adb serial> <out> [apk]   a Google TV: idle wake-ups, and the countdown while the host presses the direction keys
#   tools/playback-device-gate.sh windows <fixtures> <libVLC folder> <out>      the Windows Canvas path, for scripts/win-test.mjs run-ui-task
# Android: the sample host (kotlin/playback-ui/sample-host) is installed, run and uninstalled; media is served by this
# computer through `adb reverse` (nothing is kept on the phone); the adb server is never restarted; the lock screen is
# never touched: a locked phone is reported BLOCKED.
set -uo pipefail
cd "$(dirname "$0")/.."
mode="${1:?mac|android|windows}"; fixtures="${2:?fixtures folder}"; third="${3:?}"; out="${4:?output folder}"
mkdir -p "$out"
fail=0

case "$mode" in
mac)
  export KS_FIXTURES="$fixtures" KS_REAL_VLC="$third" JAIPLAYER_PERF=1
  ( cd kotlin/playback-engine && ./gradlew -q --console=plain :sample-host:desktop:runGate ) > "$out/mac.log" 2>&1
  code=$?
  grep -E "GATE|jaiplayer-open" "$out/mac.log"
  exit $code ;;
windows)
  # Run on the laptop by `node scripts/win-test.mjs run-ui-task`: same gate without the native layer (the Canvas path).
  export KS_FIXTURES="$fixtures" KS_REAL_VLC="$third" JAIPLAYER_PERF=1 JAIPLAYER_SCRIPT=gate/windows.script
  ( cd kotlin/playback-engine && ./gradlew -q --console=plain :sample-host:desktop:runGate ) > "$out/windows.log" 2>&1
  code=$?
  grep -E "GATE|jaiplayer-open" "$out/windows.log"
  exit $code ;;
android|tv)
  serial="$third"; apk="${5:-kotlin/playback-ui/sample-host/build/outputs/apk/debug/sample-host-debug.apk}"
  pkg=com.ks.utility.playbackui.sample
  adbs() { adb -s "$serial" "$@"; }
  port=$((20000 + RANDOM % 20000))
  python3 tools/playback-gate-server.py "$fixtures" "$port" & server=$!
  trap 'kill $server 2>/dev/null; adbs reverse --remove tcp:$port >/dev/null 2>&1; [ -n "${logger:-}" ] && kill $logger 2>/dev/null' EXIT
  adbs reverse tcp:$port tcp:$port >/dev/null || { echo "GATE BLOCKED adb reverse failed"; exit 2; }
  locked() { adbs shell dumpsys trust | grep -q "deviceLocked=1"; }
  screen_on() { adbs shell dumpsys power | grep -q "mWakefulness=Awake"; }
  adbs install -r -t "$apk" >/dev/null || { echo "GATE BLOCKED install failed"; exit 2; }
  adbs shell pm grant $pkg android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
  base="http://127.0.0.1:$port"
  # Starts the logger for the phase and waits (up to $2 s) for its RESULT line.
  waitresult() { # phase seconds
    local phase="$1" seconds="$2" i=0
    while [ $i -lt "$seconds" ]; do
      grep -q "GATE RESULT $phase " "$out/$phase.log" 2>/dev/null && return 0
      sleep 1; i=$((i + 1))
    done
    return 1
  }
  runphase() { # phase window-extra...
    local phase="$1"; shift
    : > "$out/$phase.log"
    adb -s "$serial" logcat -T 1 -v time -s ks-gate:I > "$out/$phase.log" & logger=$!   # not through adbs(): $! must be adb itself, or the logger is never stopped
    sleep 1
    if [ "$phase" = pip ]; then
      adbs shell am start -n $pkg/.gate.GateActivity -e base "$base" >/dev/null
    elif [ "$phase" = tvcountdown ]; then
      adbs shell am start -n $pkg/.gate.GateTvActivity -e base "$base" >/dev/null
    else
      adbs shell am start-foreground-service -n $pkg/.gate.GateService -e phase "$phase" -e base "$base" "$@" >/dev/null
    fi
  }
  finish() { # phase
    kill $logger 2>/dev/null; logger=""
    grep -E "GATE (PASS|FAIL|BLOCKED|RESULT|FAILURE|INFO)|WAKE " "$out/$1.log" | sed 's/^/  /'
    grep -q "GATE RESULT $1 PASS" "$out/$1.log" || fail=1
  }
  if [ "$mode" = tv ]; then phases="${GATE_PHASES:-idle tvcountdown}"; else phases="${GATE_PHASES:-idle call countdown pip background}"; fi   # GATE_PHASES="call" runs one
  focused() { adbs shell dumpsys window | grep -E "mCurrentFocus" | grep -q "$pkg"; }
  for phase in $phases; do
    echo "== $phase"
    # Only Picture-in-Picture needs the screen on and unlocked; the services run with the phone locked.
    if [ "$phase" = pip ]; then
      if ! screen_on; then adbs shell input keyevent KEYCODE_WAKEUP; sleep 2; fi
      if locked; then echo "GATE BLOCKED pip: the phone is locked (the PIN is never typed)"; fail=1; continue; fi
    fi
    if [ "$phase" = tvcountdown ] && ! screen_on; then adbs shell input keyevent KEYCODE_WAKEUP; sleep 3; fi   # a TV that went to sleep; no other key
    case "$phase" in
      pip) runphase pip; limit=120 ;;
      tvcountdown) runphase tvcountdown; limit=120 ;;
      background) runphase background -ei window 40; limit=240 ;;
      *) runphase $phase -ei window "${GATE_WINDOW:-20}"; limit=400 ;;
    esac
    if [ "$phase" = background ]; then
      i=0; while [ $i -lt 60 ] && ! grep -q "GATE READY" "$out/background.log"; do sleep 1; i=$((i + 1)); done
      sleep 2
      adbs shell input keyevent KEYCODE_SLEEP   # the screen goes off; the lock screen is never unlocked here
    fi
    if [ "$phase" = tvcountdown ]; then
      # Keys only while this app has the focus (never into another app); the focus moves left and right and up and down.
      i=0; while [ $i -lt 60 ] && ! grep -q "GATE READY dpad" "$out/tvcountdown.log"; do sleep 1; i=$((i + 1)); done
      i=0; while [ $i -lt 20 ] && ! focused; do sleep 0.5; i=$((i + 1)); done   # the window takes the focus a moment after the activity starts
      keys=(KEYCODE_DPAD_RIGHT KEYCODE_DPAD_DOWN KEYCODE_DPAD_LEFT KEYCODE_DPAD_UP); k=0
      while ! grep -q "GATE RESULT tvcountdown " "$out/tvcountdown.log" && [ $k -lt 80 ]; do
        if focused; then adbs shell input keyevent ${keys[$((k % 4))]}; k=$((k + 1)); else echo "GATE BLOCKED tvcountdown: this app does not have the focus; no key sent"; adbs shell dumpsys window | grep mCurrentFocus; break; fi
        sleep 0.6
      done
    fi
    waitresult $phase $limit || { echo "GATE FAIL $phase: no result in time"; fail=1; }
    [ "$phase" = background ] && adbs shell input keyevent KEYCODE_WAKEUP
    [ "$phase" = pip ] && adbs shell input keyevent KEYCODE_HOME
    finish $phase
  done
  adbs shell am force-stop $pkg >/dev/null 2>&1
  adbs uninstall $pkg >/dev/null 2>&1
  [ $fail = 0 ] && echo "GATE RESULT $mode PASS" || echo "GATE RESULT $mode FAIL"
  exit $fail ;;
*) echo "unknown mode $mode"; exit 2 ;;
esac
