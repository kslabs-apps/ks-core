#!/usr/bin/env bash
# Did this workflow already pass, as a pull request's check, on exactly the tree that was just
# pushed to main? `tree-passed.sh <workflow file>` writes passed=true or passed=false to
# GITHUB_OUTPUT. Only a certain yes skips a run; every doubt is a no, and the push is tested.
#
#   * The run was for a pull request whose head has the same tree as the pushed commit, and
#   * main's tip before the push is an ancestor of that head, so what the run tested (GitHub's merge
#     of the two) was that tree and nothing else.
#   * The push changed no file a cache is keyed on: only main writes the caches, so such a push runs.
#
# Needs a full checkout, GH_TOKEN with actions: read, and BEFORE (main's tip before the push).
set -uo pipefail
answer() { echo "passed=$1" >> "$GITHUB_OUTPUT"; echo "$2"; exit 0; }
[ "$GITHUB_EVENT_NAME $GITHUB_REF" = "push refs/heads/main" ] || answer false "Not a push to main."
changed="$(git diff --name-only "$BEFORE" "$GITHUB_SHA" 2> /dev/null)" || answer false "No earlier tip of main to compare with."
! grep -qE '(^|/)(Cargo\.(toml|lock)|[^/]+\.gradle\.kts|libs\.versions\.toml|gradle(-wrapper)?\.properties)$|^kotlin/archive-engine/native/' <<< "$changed" ||
  answer false "Build files changed: main runs, to write the caches."
tree="$(git rev-parse "$GITHUB_SHA^{tree}")"
heads="$(gh api "repos/$GITHUB_REPOSITORY/actions/workflows/$1/runs?event=pull_request&status=success&per_page=50" \
  --jq ".workflow_runs[] | select(.conclusion == \"success\" and .head_commit.tree_id == \"$tree\") | .head_sha")" || answer false "The earlier runs could not be read."
for head in $heads; do
  git fetch -q --no-tags origin "$head" 2> /dev/null || true
  if [ "$(git rev-parse -q --verify "$head^{tree}" 2> /dev/null)" = "$tree" ] && git merge-base --is-ancestor "$BEFORE" "$head" 2> /dev/null; then
    answer true "::notice::$1 passed on this tree in the pull request (${head:0:7}): not run again."
  fi
done
answer false "No pull request run passed on this tree."
