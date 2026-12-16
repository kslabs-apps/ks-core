#!/usr/bin/env bash
# The suite's measurements (size, start-up and CPU budgets; specs/release-workflow.md,
# "Measuring"). Prints one line of JSON, for the app's specs/budgets.json.
#
#   measure.sh cold-start <serial> <package/activity> [runs]
#       Android and Google TV: force-stop, am start -W, TotalTime; the median (5 runs).
#   measure.sh cpu <serial> <package> [seconds]
#       Android and Google TV: the app process's CPU time over the time, in percent of one core
#       (60 s). Put the app in the state to measure (idle, playing) first.
#   measure.sh mac-cpu <process pattern> [seconds]
#       This Mac: the same for the processes whose command line matches (pgrep -f).
#   measure.sh size <file or .app>...
#       Bytes of each file, or of everything inside a folder.
#
# Nothing is installed, cleared or uninstalled; cold-start stops the app, which keeps its data.
set -euo pipefail
usage() { sed -n '2,16p' "${BASH_SOURCE[0]}" >&2; exit 2; }
die() { echo "$*" >&2; exit 1; }
ADB="${KS_ADB:-$(command -v adb || echo "${ANDROID_HOME:-$HOME/Library/Android/sdk}/platform-tools/adb")}"
a() { "$ADB" -s "$serial" shell "$@" < /dev/null | tr -d '\r'; }
percent() { awk -v used="$1" -v over="$2" 'BEGIN { printf "%.1f", used * 100 / over }'; }
number() { [[ "$1" =~ ^[1-9][0-9]*$ ]] || die "$2 is a whole number above 0."; }

command="${1:-}"
[[ $# -ge 2 ]] || usage
shift
case "$command" in
    cold-start)
        [[ $# -ge 2 ]] || usage
        serial=$1 component=$2 runs=${3:-5}
        number "$runs" runs
        times=()
        for ((i = 0; i < runs; i++)); do
            a am force-stop "${component%%/*}"
            sleep "${KS_SETTLE:-2}"
            t="$(a am start -W -n "$component" | sed -n 's/^TotalTime: *//p')"
            [[ "$t" =~ ^[0-9]+$ ]] || die "am start gave no TotalTime for $component."
            times+=("$t")
        done
        median="$(printf '%s\n' "${times[@]}" | sort -n | awk '{ v[NR] = $1 } END { print (NR % 2 ? v[(NR + 1) / 2] : int((v[NR / 2] + v[NR / 2 + 1]) / 2)) }')"
        echo "{\"coldStartMs\": $median, \"runs\": [$(IFS=,; echo "${times[*]}")]}"
        ;;
    cpu)
        serial=$1 package=${2:-} seconds=${3:-60}
        [[ -n "$package" ]] || usage
        number "$seconds" seconds
        pid="$(a pidof "$package" | awk '{ print $1 }')"
        [[ -n "$pid" ]] || die "$package is not running."
        hz="$(a getconf CLK_TCK)"
        # utime and stime: fields 14 and 15, counted after the name in brackets.
        ticks() { a cat "/proc/$pid/stat" | sed 's/^.*) //' | awk '{ print $12 + $13 }'; }
        before="$(ticks)"
        sleep "$seconds"
        after="$(ticks)"
        [[ -n "$before" && -n "$after" ]] || die "$package stopped while it was measured."
        echo "{\"cpuPercentOfOneCore\": $(percent "$(awk -v a="$after" -v b="$before" -v hz="${hz:-100}" 'BEGIN { print (a - b) / hz }')" "$seconds"), \"seconds\": $seconds}"
        ;;
    mac-cpu)
        pattern=$1 seconds=${2:-60}
        number "$seconds" seconds
        pids="$(pgrep -f -- "$pattern" | grep -vx "$$" | paste -sd, - || true)"
        [[ -n "$pids" ]] || die "No process matches $pattern."
        # ps gives CPU time as [[hh:]mm:]ss.ss.
        used() { ps -o time= -p "$pids" | awk '{ n = split($1, p, ":"); s = 0; for (i = 1; i <= n; i++) s = s * 60 + p[i]; total += s } END { printf "%.2f", total }'; }
        before="$(used)"
        sleep "$seconds"
        after="$(used)"
        echo "{\"cpuPercentOfOneCore\": $(percent "$(awk -v a="$after" -v b="$before" 'BEGIN { print a - b }')" "$seconds"), \"seconds\": $seconds}"
        ;;
    size)
        parts=()
        for f in "$@"; do
            [[ -e "$f" ]] || die "No such file: $f"
            bytes="$(find "$f" -type f -exec wc -c {} + | awk '$2 != "total" { s += $1 } END { printf "%d", s }')"
            parts+=("\"$(basename "$f" | tr -d '"\\')\": $bytes")
        done
        echo "{$(IFS=,; echo "${parts[*]}")}"
        ;;
    *) usage ;;
esac
