#!/bin/bash
# swapcase.sh CASEDIR FAULT PIDMODE -- ARGV...
# Runs the stack's real swap command (ARGV = /bin/sh SCRIPT PID APP NEW OLD OPENER STATE NONCE VERSION SHA FAILED GRACE CEILING) inside CASEDIR with
# PATH shims for mv/rm/sleep/open/pgrep (fault injection and logging). Never touches anything outside CASEDIR:
# the shims refuse any path argument outside it. Writes before.txt, after.txt, run.log, verdict.txt.
# Env: AST_GUARD (an existing folder the case folder must be inside), AST_OPEN_FAILS_FOR (optional version).
# Used by the Kotlin (SwapMatrixTest) and Rust (swap_matrix) regression tests of the update swap, which
# read the verdict and compare it with shared/app-update/test/cases.tsv (issue KU-067).

set -u
casedir=$(cd -P "$1" && pwd -P); fault=$2; pidmode=$3; shift 4
guard=$(cd -P "$AST_GUARD" && pwd -P)
case "$casedir" in "$guard"/*) ;; *) echo "GUARD: $casedir outside $guard"; exit 99;; esac
case "$casedir" in /Applications*|/Users/*/Applications*) echo "GUARD: applications path"; exit 99;; esac
argv=("$@"); script=${argv[1]}; app=${argv[3]}; new=${argv[4]}; old=${argv[5]}
for p in "$app" "$new" "$old"; do case "$p" in "$casedir"/Applications/*) ;; *) echo "GUARD: $p outside $casedir/Applications"; exit 99;; esac; done
shims=$(cd -P "$(dirname "$0")/shims" && pwd -P)
mkdir -p "$casedir/state" "$casedir/tmp"; : > "$casedir/run.log"
snap() { # listing with a hash for every file; then data hashes
  ( cd "$casedir" && {
    echo "## Applications"
    find Applications -print | LC_ALL=C sort | while IFS= read -r f; do
      if [ -L "$f" ]; then echo "L $f -> $(readlink "$f")"; elif [ -d "$f" ]; then echo "D $f"; else echo "F $f $(shasum -a 256 < "$f" | cut -c1-16)"; fi
    done
    echo "## script file $script: $([ -e "$script" ] && echo present || echo absent)"
    echo "## data"
    find home/Library home/.config -type f ! -name failed-update.json 2>/dev/null | LC_ALL=C sort | while IFS= read -r f; do echo "$(shasum -a 256 < "$f" | cut -c1-16)  $f"; done
  } )
}
snap > "$casedir/before.txt"
dummy=""
if [ "$pidmode" = none ]; then
  : # nothing to run: only the before/after listing and the verdict (e.g. the installer refused or failed before any swap)
elif [ "$pidmode" = live ]; then
  /bin/sleep 300 & dummy=$!; argv[2]=$dummy
else
  /usr/bin/true & p=$!; wait $p; argv[2]=$p    # a process id that has already ended: "the app has quit"
fi
export AST_ROOT="$casedir" AST_TMPDIR="$casedir/tmp" AST_STATE="$casedir/state" AST_FAULT="$fault" AST_LOG="$casedir/run.log" AST_SHIMS="$shims"
export HOME="$casedir/home" TMPDIR="$casedir/tmp" PATH="$shims:/usr/bin:/bin"
echo "# argv: ${argv[*]}" >> "$AST_LOG"; echo "# fault: ${fault:-none}  pidmode: $pidmode" >> "$AST_LOG"
rc=none
if [ "$pidmode" != none ]; then
  set -m   # own process group, so a signal to the script never reaches this driver
  "${argv[@]}" > "$casedir/script.out" 2>&1 &
  sp=$!
  ( /bin/sleep 90; kill -9 "$sp" 2>/dev/null ) >/dev/null 2>&1 & wd=$!
  wait "$sp" 2>/dev/null; rc=$?
  kill "$wd" 2>/dev/null; [ -n "$dummy" ] && kill "$dummy" 2>/dev/null
fi
/bin/sleep 1   # let a detached "new app" start and write its marker
if [ "$rc" = none ]; then echo "# swap script not run" >> "$AST_LOG"; else echo "# script exit status: $rc ($( [ "$rc" -gt 128 ] && echo "killed by signal $((rc-128))" || echo exited))" >> "$AST_LOG"; fi
snap > "$casedir/after.txt"
pkill -f "$casedir/Applications/.*Contents/MacOS/Player" 2>/dev/null   # a fake app that is still running
# ---- verdict
ver() { /usr/bin/grep -o '<string>[0-9.]*</string>' "$1/Contents/Info.plist" 2>/dev/null | tail -1 | sed 's/<[^>]*>//g'; }
exe_of() { [ -f "$1/Contents/MacOS/Player" ] && echo ok || echo missing; }
{
  echo "case=$(basename "$casedir")"; echo "fault=${fault:-none}"; echo "script_exit=$rc"
  if [ -d "$app" ]; then echo "app_at_original_path=present version=$(ver "$app") executable=$(exe_of "$app")"; else echo "app_at_original_path=ABSENT"; fi
  oldcopies=""; newcopies=""; damaged=""
  for d in "$casedir"/Applications/* "$casedir"/Applications/.[!.]*; do
    [ -d "$d" ] || continue
    v=$(ver "$d"); rel=${d#"$casedir"/}
    if [ "$v" = 1.0.0 ]; then if [ -x "$d/Contents/MacOS/Player" ]; then oldcopies="$oldcopies $rel"; else damaged="$damaged $rel"; fi; fi
    if [ "$v" = 1.1.0 ]; then newcopies="$newcopies $rel"; fi
  done
  echo "old_bundle_copies(v1.0.0)=${oldcopies:-none}"; echo "old_bundle_damaged(no executable)=${damaged:-none}"; echo "new_bundle_copies(v1.1.0)=${newcopies:-none}"
  if [ -z "$oldcopies" ]; then rec="NO: no old bundle left"
  elif [ -d "$app" ] && [ "$(ver "$app")" = 1.0.0 ]; then rec="YES: old app in place"
  else rec="YES: restorable (manually) from${oldcopies}"; fi
  echo "old_recoverable=$rec"
  echo "applications_entries=$(LC_ALL=C ls -A "$casedir/Applications" | tr '\n' ' ')"
  echo "state_file_left=$([ -e "$casedir/Applications/.Player.app.update-state" ] && echo yes || echo no)"
  echo "failed_update=$(cat "$casedir/home/Library/Application Support/com.example.player/failed-update.json" 2>/dev/null | tr -d '\n' || true)"
  echo "script_file_left=$([ -e "$script" ] && echo yes || echo no)"
  echo "launches=$([ -f "$casedir/home/launch.log" ] && tr '\n' ';' < "$casedir/home/launch.log")"
  if diff <(sed -n '/^## data/,$p' "$casedir/before.txt") <(sed -n '/^## data/,$p' "$casedir/after.txt") >/dev/null; then
    echo "test_data=UNCHANGED ($(sed -n '/^## data/,$p' "$casedir/after.txt" | grep -c '  home/') files, sha256 equal)"
  else echo "test_data=CHANGED"; fi
  echo "polls=$(cat "$casedir/state/pgrep" 2>/dev/null || echo 0)"
  echo "guard_refusals=$(grep -c 'GUARD REFUSED' "$casedir/run.log")"
} > "$casedir/verdict.txt"
cat "$casedir/verdict.txt" 2>/dev/null
