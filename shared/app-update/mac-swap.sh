#!/bin/sh
# KS-Suite macOS in-place update: the one swap script both stacks run (Kotlin `MacInstall.kt`
# and Rust `install/signed.rs` embed this file; specs/app-update.md, "Keeping the previous app").
# Started detached by the installer, it waits for the running app to quit, puts the new app where
# the old one is, opens it, and keeps the old app until the new one has shown that it started:
#
#   confirmed   the new app wrote `confirmed <nonce>` to the state file (UpdateConfirm.confirmStartup,
#               on its first window); the old app is deleted at once.
#   grace       no sign from the new app for GRACE seconds, but its program is running: an app that
#               does not call the helper yet (it never wrote `started <nonce>`); the old app is deleted.
#   dead        the new app's program is not running: never seen in UNSEEN polls (about 10 s; macOS can
#               take seconds to check and start a freshly copied app), or gone for GONE polls in a row
#               once it was seen or had written `started <nonce>`: rolled back.
#   timeout     the app called the helper at start (`started <nonce>`) but never confirmed within
#               CEILING seconds: stopped and rolled back.
#
# While this script runs it alone deletes the old app: the app's helper only writes its marks, and
# cleans up only what a dead script left (KU-074). A rollback never removes the app in place before
# the old one is there to take over: it looks for a late `confirmed` first, does nothing without an
# old app, and swaps by renaming, so a failure puts the new app back.
#
# A rollback puts the old app back, opens it, and writes the per-user failed-update.json
# ({version, sha256, at}) so the installer does not offer the same file again unasked.
# Arguments: process id, the app, the new app beside it, where the old one is kept, the opener
# (`/usr/bin/open`, called as `open -n APP`), the state file, its nonce, the new app's version, the
# sha256 of its disk image, the failed-update.json path, GRACE and CEILING in seconds.
# A hang-up (the app's session ending) must not stop the swap half way.
trap '' HUP
pid="$1"; app="$2"; new="$3"; old="$4"; opener="$5"; state="$6"; nonce="$7"
version="$8"; sha="$9"; failed="${10}"; grace="${11}"; ceiling="${12}"
UNSEEN=20; GONE=5
# Every path removed below is one of these: never run without them.
if [ -z "$app" ] || [ -z "$new" ] || [ -z "$old" ] || [ -z "$state" ]; then exit 2; fi
record_failure() {
    r=$(printf '%s' "${1:-swap_failed}" | tr -c 'A-Za-z0-9._+-' '_')
    mkdir -p "$(dirname "$failed")" 2>/dev/null
    v=$(printf '%s' "$version" | tr -c 'A-Za-z0-9._+-' '_')
    s=$(printf '%s' "$sha" | tr -c 'A-Fa-f0-9' '_')
    # Written beside it and renamed, so a reader never sees half a record.
    if printf '{"version":"%s","sha256":"%s","at":"%s","reason":"%s"}\n' "$v" "$s" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$r" > "$failed.$$.tmp" 2>/dev/null; then
        mv -f "$failed.$$.tmp" "$failed" 2>/dev/null || rm -f "$failed.$$.tmp"
    fi
}
tries=0
while kill -0 "$pid" 2>/dev/null; do
    tries=$((tries + 1))
    # An app that never quits keeps itself: nothing is replaced under a running program.
    if [ "$tries" -gt 600 ]; then record_failure "app_still_running"; rm -rf "$new"; rm -f "$state" "$0"; exit 1; fi
    sleep 0.2
done
# The new app's own program, as a pattern for pgrep (the path, with regular-expression marks escaped).
pattern=$(printf '%s/Contents/MacOS/' "$app" | sed 's/[][\\.*^$()+?{}|]/\\&/g')
running() { pgrep -f "$pattern" >/dev/null 2>&1; }
marked() { grep -q "^$1 $nonce\$" "$state" 2>/dev/null; }
# Puts the old app back and opens it. Without an old app nothing is touched (status 1).
restore() {
    [ -d "$old" ] || return 1
    if [ -e "$app" ]; then
        rm -rf "$new"
        [ -e "$new" ] || mv "$app" "$new"
    fi
    if [ ! -e "$app" ] && ! mv "$old" "$app"; then
        # The old app stays where it is kept; the new one is better than none.
        mv "$new" "$app"
    fi
    # With no app in place both copies are kept.
    [ ! -e "$app" ] || rm -rf "$new"
    rm -f "$state"
    "$opener" -n "$app"
}
rollback() {
    # Confirmed since the last look: the update is good.
    if marked confirmed; then rm -rf "$old"; rm -f "$state"; return; fi
    # Nothing to go back to: the new app stays, and stays running.
    if [ ! -d "$old" ]; then rm -f "$state"; return; fi
    record_failure "${verdict:-open_failed}"
    if running; then pkill -TERM -f "$pattern" 2>/dev/null; sleep 1; pkill -KILL -f "$pattern" 2>/dev/null; fi
    restore || rm -f "$state"
}
rm -rf "$old"
# A leftover that cannot be removed would take the app inside it: then nothing is replaced.
if [ ! -e "$old" ] && mv "$app" "$old"; then
    if ! mv "$new" "$app"; then
        # The new app could not be put in place: record failure and bring the old one back.
        record_failure "move_new_failed"
        restore || rm -f "$state"
    elif ! "$opener" -n "$app"; then
        rollback
    else
        waited=0; gone=0; seen=0; limit=$UNSEEN; verdict=""
        while [ -z "$verdict" ]; do
            if marked confirmed; then verdict=confirmed
            elif running; then gone=0; seen=1; limit=$GONE
            else
                # It ran between two looks: from here on it counts as seen.
                if [ "$seen" -eq 0 ] && marked started; then gone=0; seen=1; limit=$GONE; fi
                gone=$((gone + 1))
            fi
            if [ -z "$verdict" ]; then
                if [ "$gone" -ge "$limit" ]; then verdict=dead
                elif [ "$waited" -ge $((grace * 2)) ] && [ "$gone" -eq 0 ] && ! marked started; then verdict=grace
                elif [ "$waited" -ge $((ceiling * 2)) ]; then verdict=timeout
                fi
            fi
            if [ -z "$verdict" ]; then sleep 0.5; waited=$((waited + 1)); fi
        done
        case "$verdict" in
            confirmed|grace) rm -rf "$old"; rm -f "$state" ;;
            *) rollback ;;
        esac
    fi
else
    record_failure "move_old_failed"
    rm -rf "$new"
    rm -f "$state"
    "$opener" -n "$app"
fi
rm -f "$0"
