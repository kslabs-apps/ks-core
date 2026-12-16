#!/usr/bin/env bash
# Which of ci.yml's jobs a change needs: changed file paths on standard input, one per line;
# prints kotlin=<modules>, rust=<true|false> and typescript=<true|false>. The rules, read from the
# modules' build files, are in typescript/tools/ci-changes.mjs (AST-044).
set -euo pipefail
exec node "$(dirname "$0")/../typescript/tools/ci-changes.mjs"
