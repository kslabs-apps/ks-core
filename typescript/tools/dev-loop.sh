#!/usr/bin/env bash
# The fast fix loop shared by the suite's apps (specs/dev-loop.md), from KS JaiPlayer's script:
# tests what changed, then builds the DEV build here and installs it on this Mac and on the phone
# and Google TV connected over adb. Nothing is pushed.
#
#   scripts/dev-loop.sh [mac] [android] [tv] [windows-check]
#                 those targets; none named: the ones the changes touch (phone is android)
#   --all-tests   every test in ALL_TESTS, not only the affected ones
#   --plan        only say what would be tested, built and installed
#   --ci [<run>]  nothing built here: wait for the CI DEV build of this commit (or the run given),
#                 check its files against SHA256SUMS, install them and open each once
#
# An app's scripts/dev-loop.sh only calls this file; what is the app's own is in
# scripts/dev-loop.conf (bash, read from the app's root):
#
#   FILE_STEM=ks-app                       the release workflow's app-name
#   APP_ID=com.ks.app.dev                  the Android DEV application ID (TV_APP_ID if it differs)
#   PHONE_TASK=:mobile:android:assembleRelease   PHONE_DIR=mobile/android        (empty: no phone)
#   TV_TASK=:tv:google-tv:assembleRelease        TV_DIR=tv/google-tv             (empty: no TV)
#   MAC_APPS=("com.ks.app.dev|KS App DEV|:desktop:mac:createDistributable|desktop/mac/build/compose/binaries/main/app/KS App DEV.app|")
#                 one per desktop app: ID | name | task | built .app | file infix in CI files
#   WINDOWS_TASK=:desktop:windows:compileKotlin  compiled here; Windows is built and run by CI
#   ALL_TESTS=(check)                      the whole local test set
#   affected() { ... }                     optional: for one changed path, call `target mac phone
#                                          tv windows` and `test_task <task>`
#
# Changes are counted from where this branch left origin/main (KS_BASE picks another commit), committed or not.
# Installs run side by side and never uninstall anything. Local Android builds need the DEV
# signing key: KS_DEV_SIGNING, a properties file outside the repository (default
# ~/.ks/<FILE_STEM>-dev-signing.properties, else ~/.ks/dev-signing.properties). Its values are
# never printed. CI builds are already signed.
set -euo pipefail

root="${KS_APP_ROOT:-$(git rev-parse --show-toplevel)}"
cd "$root"
usage() { sed -n '2,12p' "${BASH_SOURCE[0]}" >&2; exit 2; }
die() { echo "$*" >&2; exit 1; }

FILE_STEM= APP_ID= TV_APP_ID= PHONE_TASK= PHONE_DIR=mobile/android TV_TASK= TV_DIR=tv/google-tv WINDOWS_TASK=
MAC_APPS=()
ALL_TESTS=(check)
[[ -f scripts/dev-loop.conf ]] || die "No scripts/dev-loop.conf in $root (see ${BASH_SOURCE[0]})."
# shellcheck disable=SC1091
source scripts/dev-loop.conf
[[ -n "$FILE_STEM" ]] || die "scripts/dev-loop.conf sets no FILE_STEM."
TV_APP_ID="${TV_APP_ID:-$APP_ID}"
[[ -z "$PHONE_TASK$TV_TASK" || "$APP_ID" == com.ks.*.dev ]] || die "APP_ID must be the DEV ID, com.ks.<app>.dev."

# safe-rm script: begin
canon_path() {
    local p="$1" tail="" cur base parent resolved
    [[ -n "$p" ]] || return 1
    while [[ "$p" != "/" && "$p" == */ ]]; do p="${p%/}"; done
    [[ "$p" == /* ]] || p="$PWD/$p"
    cur="$p"
    while [[ ! -d "$cur" || -L "$cur" ]]; do
        if [[ -L "$cur" && -d "$cur" ]]; then
            resolved="$(cd -P -- "$cur" 2>/dev/null && pwd -P)" || return 1
            if [[ "$resolved" == "/" ]]; then printf '/%s\n' "$tail"; else printf '%s\n' "${resolved}${tail:+/$tail}"; fi
            return 0
        fi
        base="${cur##*/}"
        parent="${cur%/*}"
        [[ -n "$parent" ]] || parent="/"
        if [[ -n "$base" && "$base" != "." ]]; then
            [[ "$base" != ".." ]] || return 1
            tail="$base${tail:+/$tail}"
        fi
        [[ "$cur" != "$parent" ]] || break
        cur="$parent"
    done
    resolved="$(cd -P -- "$cur" 2>/dev/null && pwd -P)" || return 1
    if [[ "$resolved" == "/" ]]; then printf '/%s\n' "$tail"; else printf '%s\n' "${resolved}${tail:+/$tail}"; fi
}

safe_rm_rf() {
    local target="${1:-}" resolved="" home_canon="" aidt_canon=""
    [[ -n "$target" ]] || die "Refusing rm -rf on empty path."
    [[ -n "${HOME:-}" && "$HOME" != "/" ]] || die "Refusing rm -rf without a valid HOME directory."
    resolved="$(canon_path "$target")" || die "Refusing rm -rf on unresolved path '$target'."
    home_canon="$(canon_path "$HOME")" || die "Refusing rm -rf: cannot resolve HOME '$HOME'."
    aidt_canon="$home_canon/Applications/aiDevTest"
    case "$resolved" in
        / | /Applications* | /System*)
            die "Refusing rm -rf on protected system path '$resolved'." ;;
    esac
    [[ "$resolved" != "$home_canon" && "$resolved" != "$home_canon/Applications" && "$resolved" != "$aidt_canon" ]] ||
        die "Refusing rm -rf on '$resolved'."
    if [[ "$resolved" != "$aidt_canon"/* && "$resolved" != "$home_canon"/* ]]; then
        die "Refusing rm -rf outside \$HOME/Applications/aiDevTest or \$HOME/: '$resolved'."
    fi
    rm -rf -- "$resolved"
}
# safe-rm script: end

applications="${KS_APPLICATIONS:-$HOME/Applications/aiDevTest}"
validate_applications() {
    local target="${1:-}" resolved=""
    [[ -n "$target" ]] || die "Refusing empty install target (default: \$HOME/Applications/aiDevTest)."
    case "$target" in
        / | /Applications* | /System*)
            die "Refusing install target '$target': installing into /Applications or /System is forbidden (default: \$HOME/Applications/aiDevTest)." ;;
    esac
    resolved="$(canon_path "$target")" || die "Refusing invalid install target '$target'."
    case "$resolved" in
        / | /Applications* | /System*)
            die "Refusing install target '$target' (resolves to '$resolved'): installing into /Applications or /System is forbidden (default: \$HOME/Applications/aiDevTest)." ;;
    esac
    applications="$resolved"
}
validate_applications "$applications"

plan_only= all_tests= asked="" ci= ci_run=
for arg in "$@"; do
    case "$arg" in
        mac | phone | tv) asked="$asked $arg" ;;
        android) asked="$asked phone" ;;
        windows-check) asked="$asked windows" ;;
        --all-tests) all_tests=1 ;;
        --plan) plan_only=1 ;;
        --ci) ci=1 ;;
        [0-9]*) [[ -n "$ci" ]] || usage; ci_run=$arg ;;
        *) usage ;;
    esac
done

# ---- What changed -------------------------------------------------------------------------------
mac= phone= tv= windows=
tests=()
target() { local t; for t in "$@"; do case "$t" in mac | phone | tv | windows) printf -v "$t" 1 ;; *) die "affected: unknown target $t" ;; esac; done; }
test_task() {
    local t
    for t in ${tests[@]+"${tests[@]}"}; do [[ "$t" != "$1" ]] || return 0; done
    tests+=("$1")
}
# The suite's platform folders; anything else (shared code, build files, ks-utility) is all.
if ! declare -F affected > /dev/null; then
    affected() {
        case "$1" in
            mobile/android/*) target phone ;;
            tv/google-tv/*) target tv ;;
            desktop/mac/*) target mac ;;
            desktop/windows/*) target windows ;;
            *) target mac phone tv windows ;;
        esac
        local t
        for t in "${ALL_TESTS[@]}"; do test_task "$t"; done
    }
fi

base="${KS_BASE:-origin/main}"
git rev-parse --verify -q "$base^{commit}" > /dev/null || die "No commit $base to compare with (set KS_BASE)."
changed="$( { git diff --name-only "$(git merge-base "$base" HEAD)" --; git ls-files --others --exclude-standard; } | sort -u)"
while IFS= read -r file; do
    case "$file" in
        "" | *.md | specs/* | .github/* | .claude/* | scripts/*) ;;
        *) affected "$file" ;;
    esac
done <<< "$changed"
if [[ -n "$all_tests" ]]; then for t in "${ALL_TESTS[@]}"; do test_task "$t"; done; fi
if [[ -n "$asked" ]]; then
    mac= phone= tv= windows=
    # shellcheck disable=SC2086
    target $asked
fi
if [[ -n "$ci" ]]; then
    tests=() windows=
    if [[ -z "$asked" ]]; then mac=1 phone=1 tv=1; fi
fi
((${#MAC_APPS[@]})) || mac=
[[ -n "$PHONE_TASK" ]] || phone=
[[ -n "$TV_TASK" ]] || tv=
[[ -n "$WINDOWS_TASK" ]] || windows=

# ---- Where to install ---------------------------------------------------------------------------
ADB="${KS_ADB:-$(command -v adb || echo "${ANDROID_HOME:-$HOME/Library/Android/sdk}/platform-tools/adb")}"
phone_serial= tv_serial=
if [[ -n "$phone$tv" && -x "$ADB" ]]; then
    # Real devices before emulators.
    for serial in $("$ADB" devices | awk 'NR > 1 && $2 == "device" { print $1 }' | awk '/^emulator-/ { e = e $0 "\n"; next } { print } END { printf "%s", e }'); do
        if "$ADB" -s "$serial" shell pm list features < /dev/null | grep -q 'android.software.leanback'; then
            tv_serial="${tv_serial:-$serial}"
        else
            phone_serial="${phone_serial:-$serial}"
        fi
    done
fi
skipped=()
if [[ -n "$phone" && -z "$phone_serial" ]]; then phone=; skipped+=("phone: none connected"); fi
if [[ -n "$tv" && -z "$tv_serial" ]]; then tv=; skipped+=("Google TV: none connected"); fi
if [[ -n "$mac" && "$(uname -s)" != Darwin ]]; then mac=; skipped+=("mac: this is not a Mac"); fi

signing="${KS_DEV_SIGNING:-$HOME/.ks/$FILE_STEM-dev-signing.properties}"
[[ -n "${KS_DEV_SIGNING:-}" || -f "$signing" ]] || signing="$HOME/.ks/dev-signing.properties"
if [[ -z "$ci" && -n "$phone$tv" && ! -f "$signing" ]]; then
    phone= tv=
    skipped+=("Android: no DEV signing file in ~/.ks/")
fi

echo "Tests:   ${tests[*]:-none}"
echo "Install:$([[ -z "$mac" ]] || printf ' mac')$([[ -z "$phone" ]] || printf ' phone(%s)' "$phone_serial")$([[ -z "$tv" ]] || printf ' tv(%s)' "$tv_serial")"
[[ -z "$windows" ]] || echo "Check:   Windows compiles ($WINDOWS_TASK); CI builds and runs it"
for reason in ${skipped[@]+"${skipped[@]}"}; do echo "Skipped: $reason"; done
[[ -z "$plan_only" ]] || exit 0

# ---- Installing ---------------------------------------------------------------------------------
install_apk() { # <serial> <apk> <app ID> <launcher category, to open it once; empty: do not open>
    # -r keeps the app's data. A signature mismatch fails here; nothing is ever uninstalled.
    "$ADB" -s "$1" install -r "$2" < /dev/null
    [[ -z "$4" ]] || "$ADB" -s "$1" shell monkey -p "$3" -c "$4" 1 < /dev/null > /dev/null
}

forget_app() { # <a .app of ours that is no longer needed>
    [[ -d "$1" ]] || return 0
    /System/Library/Frameworks/CoreServices.framework/Frameworks/LaunchServices.framework/Support/lsregister \
        -u "$1" 2> /dev/null || true
    safe_rm_rf "$1"
}

install_mac() { # <the .app> <bundle ID> <app name> <open it once: 1 or empty>
    validate_applications "$applications"
    local installed="$applications/$3.app" previous="$root/build/dev-loop/previous/$2"
    local running="$installed/Contents/MacOS/"
    [[ -n "$3" && "$3" != */* && "$3" != "." && "$3" != ".." ]] || { echo "Invalid app name: $3" >&2; return 1; }
    [[ "$2" == com.ks.*.dev ]] || { echo "Not a DEV bundle ID: $2" >&2; return 1; }
    [[ "$(/usr/libexec/PlistBuddy -c 'Print :CFBundleIdentifier' "$1/Contents/Info.plist")" == "$2" ]] ||
        { echo "Not the DEV app $2: $1" >&2; return 1; }
    if pgrep -f "$running" > /dev/null; then
        osascript -e "tell application id \"$2\" to quit" || true
        for _ in 1 2 3 4 5 6 7 8 9 10; do pgrep -f "$running" > /dev/null || break; sleep 0.5; done
        ! pgrep -f "$running" > /dev/null || { echo "$3 is still running: quit it and run again." >&2; return 1; }
    fi
    # The app replaced is kept aside only until the new one is in place, and comes back if the copy
    # fails. Checked by hand: a caller may test this function, which turns "stop on error" off in it.
    mkdir -p "$applications"
    safe_rm_rf "$previous"
    mkdir -p "$previous"
    [[ ! -d "$installed" ]] || mv "$installed" "$previous/" || return 1
    if ! ditto "$1" "$installed"; then
        safe_rm_rf "$installed"
        [[ ! -d "$previous/$3.app" ]] || mv "$previous/$3.app" "$installed"
        return 1
    fi
    forget_app "$previous/$3.app"
    # A copy built here goes too, so Spotlight and Launchpad show only the installed apps. The next
    # build makes it again.
    case "$1" in desktop/*/build/*) forget_app "$root/$1" ;; esac
    [[ -z "$4" ]] || open "$installed"
}

# Each install runs by itself; their output is shown together at the end, with one line each.
pids=() names=()
logs="build/dev-loop/logs"
in_parallel() { # <name> <command...>
    mkdir -p "$logs"
    local name="$1"
    shift
    # A fresh shell with -e, so a failed step fails the install even though the wait below tests it.
    (set -e; "$@") > "$logs/$name.log" 2>&1 &
    pids+=($!)
    names+=("$name")
}
wait_for_installs() {
    local i failed=0
    for i in ${pids[@]+"${!pids[@]}"}; do
        if wait "${pids[$i]}"; then
            echo "Installed: ${names[$i]}"
        else
            echo "FAILED:    ${names[$i]}"
            tail -n 5 "$logs/${names[$i]}.log" >&2
            failed=1
        fi
    done
    return $failed
}
mac_field() { cut -d '|' -f "$2" <<< "$1"; } # <MAC_APPS entry> <field>

start=$SECONDS
phase() { echo "== $1 ($((SECONDS - start))s so far)"; }
gradle() { "${KS_GRADLEW:-./gradlew}" -q "$@"; }

# ---- A CI DEV build -----------------------------------------------------------------------------
if [[ -n "$ci" ]]; then
    if [[ -z "$ci_run" ]]; then
        ci_run="$(gh run list --workflow release.yml --event workflow_dispatch \
            --commit "$(git rev-parse HEAD)" --limit 1 --json databaseId --jq '.[0].databaseId // empty')"
        [[ -n "$ci_run" ]] || die "No CI DEV build of this commit."
    fi
    phase "Waiting for CI DEV build $ci_run"
    gh run watch "$ci_run" --exit-status > /dev/null
    dir="build/dev-loop/ci/$ci_run"
    if [[ ! -d "$dir" ]]; then
        phase "Download"
        safe_rm_rf "$dir.part"
        gh run download "$ci_run" --name dev-release-files --dir "$dir.part"
        mv "$dir.part" "$dir"
    fi
    phase "Checksums"
    # Every file that is installed must be listed and match.
    (cd "$dir/files" && shasum -a 256 -c ../meta/SHA256SUMS > /dev/null) || die "The CI files do not match SHA256SUMS."
    ci_file() { # <name pattern>: the one listed file that matches, or nothing
        local found
        found="$(find "$dir/files" -maxdepth 1 -name "$1")"
        [[ -n "$found" && "$found" != *$'\n'* ]] || return 1
        grep -qF "$(basename "$found")" "$dir/meta/SHA256SUMS" && echo "$found"
    }
    phase "Install"
    if [[ -n "$phone" ]]; then
        apk="$(ci_file "$FILE_STEM-dev-*-android.apk")" || die "No checked, signed android APK in the CI files."
        in_parallel phone install_apk "$phone_serial" "$apk" "$APP_ID" android.intent.category.LAUNCHER
    fi
    if [[ -n "$tv" ]]; then
        apk="$(ci_file "$FILE_STEM-dev-*-google-tv.apk")" || die "No checked, signed google-tv APK in the CI files."
        in_parallel tv install_apk "$tv_serial" "$apk" "$TV_APP_ID" android.intent.category.LEANBACK_LAUNCHER
    fi
    if [[ -n "$mac" ]]; then
        install_dmg() { # <dmg> <mount point> <bundle ID> <name>
            local failed=0
            mkdir -p "$2"
            hdiutil attach -nobrowse -readonly -mountpoint "$2" "$1" > /dev/null
            install_mac "$2/$4.app" "$3" "$4" 1 || failed=1
            hdiutil detach "$2" > /dev/null
            return $failed
        }
        for entry in "${MAC_APPS[@]}"; do
            id="$(mac_field "$entry" 1)" name="$(mac_field "$entry" 2)" infix="$(mac_field "$entry" 5)"
            # ...-dev+<7 characters of the commit>[-infix]-macos-arm64.dmg
            dmg="$(ci_file "$FILE_STEM-dev-*-dev+???????${infix:+-$infix}-macos-arm64.dmg")" || die "No checked dmg of $name in the CI files."
            in_parallel "mac-$id" install_dmg "$dmg" "$dir/mount-$id" "$id" "$name"
        done
    fi
    wait_for_installs || exit 1
    phase "Done"
    exit 0
fi

# ---- Test, build, install -----------------------------------------------------------------------
# A failed test stops here: nothing is built or installed.
if ((${#tests[@]})); then
    phase "Tests"
    gradle "${tests[@]}"
fi

tag="$(git describe --tags --abbrev=0 --match 'v[0-9]*' --match '*-v[0-9]*' 2> /dev/null || echo v0.0.0)"
version="${tag##*v}"
IFS=. read -r major minor patch <<< "$version"
# The release workflow's version code (major, minor, patch), raised to what a device already has:
# a CI DEV build of a later version must not make this one a downgrade, which Android refuses.
code=$((10#$major * 10000 + 10#$minor * 100 + 10#$patch))
for pair in ${phone:+"$phone_serial|$APP_ID"} ${tv:+"$tv_serial|$TV_APP_ID"}; do
    installed_code="$("$ADB" -s "${pair%%|*}" shell dumpsys package "${pair#*|}" < /dev/null |
        sed -n 's/.*versionCode=\([0-9]*\).*/\1/p' | head -n 1)"
    installed_code=$((${installed_code:-0} % 1000000000)) # a TV app may offset its code by this
    ((installed_code <= code)) || code=$installed_code
done
version="$((code / 10000)).$((code / 100 % 100)).$((code % 100))"
dev_version="$version-dev+$(git rev-parse --short=7 HEAD)"
[[ -z "$(git status --porcelain)" ]] || dev_version="${dev_version}local"
props=("-PksVariant=dev" "-PksDevVersion=$dev_version" "-PversionName=$version" "-PversionCode=$code")

builds=()
if [[ -n "$mac" ]]; then for entry in "${MAC_APPS[@]}"; do builds+=("$(mac_field "$entry" 3)"); done; fi
[[ -z "$phone" ]] || builds+=("$PHONE_TASK")
[[ -z "$tv" ]] || builds+=("$TV_TASK")
[[ -z "$windows" ]] || builds+=("$WINDOWS_TASK")
if ((${#builds[@]} == 0)); then phase "Nothing to build"; exit 0; fi

if [[ -n "$phone$tv" ]]; then
    value() { sed -n "s/^$1=//p" "$signing" | head -n 1; }
    SIGNING_STORE_FILE="$(value storeFile)"
    SIGNING_STORE_PASSWORD="$(value storePassword)"
    SIGNING_KEY_ALIAS="$(value keyAlias)"
    SIGNING_KEY_PASSWORD="$(value keyPassword)"
    # All four, or Gradle would take a missing one from keystore.properties: the production key.
    for name in SIGNING_STORE_FILE SIGNING_STORE_PASSWORD SIGNING_KEY_ALIAS SIGNING_KEY_PASSWORD; do
        [[ -n "${!name}" ]] || die "The DEV signing file is missing a value for $name."
        export "${name?}"
    done
    [[ -f "$SIGNING_STORE_FILE" ]] || die "The DEV signing file names a keystore that does not exist."
fi

phase "Build $dev_version"
gradle "${builds[@]}" "${props[@]}"

apk_in() { find "$1/build/outputs/apk/release" -name '*.apk' | head -n 1; }
phase "Install"
if [[ -n "$phone" ]]; then apk="$(apk_in "$PHONE_DIR")"; in_parallel phone install_apk "$phone_serial" "$apk" "$APP_ID" ""; fi
if [[ -n "$tv" ]]; then apk="$(apk_in "$TV_DIR")"; in_parallel tv install_apk "$tv_serial" "$apk" "$TV_APP_ID" ""; fi
if [[ -n "$mac" ]]; then
    for entry in "${MAC_APPS[@]}"; do
        in_parallel "mac-$(mac_field "$entry" 1)" install_mac "$(mac_field "$entry" 4)" "$(mac_field "$entry" 1)" "$(mac_field "$entry" 2)" ""
    done
fi
wait_for_installs || exit 1
phase "Done"
