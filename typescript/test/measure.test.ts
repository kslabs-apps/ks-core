// The measuring script (typescript/tools/measure.sh), with a stand-in for adb.
import { test } from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { chmodSync, mkdirSync, mkdtempSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

const tool = fileURLToPath(new URL("../tools/measure.sh", import.meta.url));
const posix = process.platform !== "win32";

test("cold start is the median, CPU the share of one core, size the bytes", { skip: !posix }, () => {
  const dir = mkdtempSync(join(tmpdir(), "ks-measure-"));
  writeFileSync(join(dir, "adb"), `#!/bin/sh
shift 3
case "$*" in
  "am start -W -n com.x/.Main") n=$(cat "${dir}/n" 2>/dev/null || echo 0); echo $((n + 1)) > "${dir}/n"; set -- 900 100 120; shift $n; echo "TotalTime: $1" ;;
  "pidof com.x") echo 42 ;;
  "getconf CLK_TCK") echo 100 ;;
  "cat /proc/42/stat") if [ -f "${dir}/s" ]; then t=60; else t=10; : > "${dir}/s"; fi; echo "42 (a b) S 1 1 1 1 1 1 1 1 1 1 $t 0 0" ;;
esac
`);
  chmodSync(join(dir, "adb"), 0o755);
  const run = (...args: string[]) => {
    const r = spawnSync("bash", [tool, ...args], { encoding: "utf8", env: { PATH: process.env.PATH, KS_ADB: join(dir, "adb"), KS_SETTLE: "0" } });
    assert.equal(r.status, 0, r.stderr);
    return JSON.parse(r.stdout);
  };
  assert.deepEqual(run("cold-start", "S", "com.x/.Main", "3"), { coldStartMs: 120, runs: [900, 100, 120] });
  assert.deepEqual(run("cpu", "S", "com.x", "1"), { cpuPercentOfOneCore: 50, seconds: 1 });
  mkdirSync(join(dir, "A.app/c"), { recursive: true });
  writeFileSync(join(dir, "A.app/c/f"), "12345");
  writeFileSync(join(dir, "A.app/g"), "12");
  assert.deepEqual(run("size", join(dir, "A.app")), { "A.app": 7 });
});
