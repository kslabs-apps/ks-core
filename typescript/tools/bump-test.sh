#!/usr/bin/env bash
# The app's tests as ks-utility-bump.yml runs them (AST-024, KU-047), once after the pin move and
# again on a rebased tree: `KS_TEST="<command>" bash bump-test.sh`.
#
# A failure that is a download (Maven Central, the Gradle plugin portal, npm, crates.io not
# answering; typescript/tools/failure-class.mjs decides) is retried, and named as such: it says
# nothing about the new tag. Up to three runs,
# with a pause before each retry (KS_RETRY_SLEEP, default "30 90" seconds). From the second run
# Gradle prints stack traces, so the cause of a "could not resolve plugin artifact" (a 403, a
# timeout, a refused connection) is in the log; the plain message names none (ks-zipextractor run
# 49313746892: org.jetbrains.kotlin.jvm 2.4.21, twice, 30 s apart, with an empty Gradle cache).
# With GITHUB_OUTPUT set it writes `download=true` when the last failure was a download.
set -uo pipefail
: "${KS_TEST:?KS_TEST is the test command of the app}"
log="${KS_TEST_LOG:-${RUNNER_TEMP:-/tmp}/tests.log}"
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# One classifier for every retry (failure-class.mjs): a download that did not work, and nothing the tree did.
is_download() { node "$here/failure-class.mjs" "$log" > /dev/null; }
read -r -a pauses <<< "${KS_RETRY_SLEEP:-30 90}"
home="${GRADLE_USER_HOME:-$HOME/.gradle}"

run_tests() {
  set +e
  ( eval "$KS_TEST" ) 2>&1 | tee "$log"
  code=${PIPESTATUS[0]}
  set -e
}

set -e
run_tests
attempt=1
while [ "$code" -ne 0 ] && is_download && [ "$attempt" -le "${#pauses[@]}" ]; do
  echo "::warning::The tests failed on a download; trying again after ${pauses[$((attempt - 1))]} s (run $((attempt + 1)))."
  sleep "${pauses[$((attempt - 1))]}"
  if [ -f "$home/gradle.properties" ] && ! grep -q '^org.gradle.logging.stacktrace' "$home/gradle.properties"; then
    echo "org.gradle.logging.stacktrace=all" >> "$home/gradle.properties"
  fi
  # A fresh process for every try, also for a test command without --no-daemon.
  if [ -x ./gradlew ]; then ./gradlew --stop > /dev/null 2>&1 || true; fi
  run_tests
  attempt=$((attempt + 1))
done
# Gradle's message never says why a plugin was "not found". Ask once more at debug level and keep only
# the lines with the repositories' answers (KU-077: Maven Central's 429). Never changes the verdict.
if [ "$code" -ne 0 ] && is_download && [ -x ./gradlew ]; then
  echo "--- What the repositories answered:"
  limit=(); if command -v timeout > /dev/null; then limit=(timeout 180); fi
  { ${limit[@]+"${limit[@]}"} ./gradlew --no-daemon --debug help 2>&1 || true; } \
    | grep -oE '(HTTP [45][0-9]{2}|status code [45][0-9]{2}|Could not (GET|HEAD)|disabled due to|timed out|Connection (refused|reset)).{0,200}' | sort | uniq -c | head -20 || true
fi
if [ "$code" -ne 0 ] && is_download && [ -n "${GITHUB_OUTPUT:-}" ]; then echo "download=true" >> "$GITHUB_OUTPUT"; fi
exit "$code"
