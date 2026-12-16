# Shared by the shims. Expects: AST_ROOT (case root), AST_STATE (counter dir), AST_FAULT (comma list),
# AST_LOG (log file). Real tools are called by absolute path only after a guard.
cmd="$(basename "$0")"
mkdir -p "$AST_STATE"
n=$(( $(cat "$AST_STATE/$cmd" 2>/dev/null || echo 0) + 1 )); echo "$n" > "$AST_STATE/$cmd"
echo "[$cmd#$n] $*" >> "$AST_LOG"
# Guard: every path argument of mv/rm must be inside the case root (never anything else).
guard() { for a in "$@"; do case "$a" in -*) ;; "$AST_ROOT"/*|"$AST_TMPDIR"/*) ;; *) echo "[GUARD REFUSED $cmd] $a" >> "$AST_LOG"; exit 99;; esac; done; }
# fault spec items: cmd:n:when[:SIG]   when = fail | before | after | mid; open:n:late:SECONDS; pgrep:n:confirm
fault_for() { # prints "when sig" for this call, if any
  oldifs=$IFS; IFS=,; for f in $AST_FAULT; do IFS=$oldifs
    c=${f%%:*}; r=${f#*:}; k=${r%%:*}; r=${r#*:}; w=${r%%:*}; s=${r#*:}; [ "$s" = "$r" ] && s=KILL
    if [ "$c" = "$cmd" ] && [ "$k" = "$n" ]; then echo "$w $s"; return; fi
  done; IFS=$oldifs; }
killparent() { echo "[$cmd#$n] interrupt: kill -$1 script (pid $PPID)" >> "$AST_LOG"; kill -"$1" "$PPID"; }
