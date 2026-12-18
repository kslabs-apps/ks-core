// One subpath per helper (specs/plan-modules.md): each resolves by the package's own name, and
// the root export still holds everything they do.
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

test("each helper has its own subpath, and the root export holds them all", async () => {
  // Specifiers in variables: the package refers to itself by name.
  const root: Record<string, unknown> = await import("ks-utility" as string);
  const pkg = JSON.parse(readFileSync(new URL("../../package.json", import.meta.url), "utf8"));
  assert.equal(pkg.sideEffects, false);
  const seen = new Set<string>();
  for (const sub of ["app-update", "format", "lang", "theme", "updates-section"]) {
    const helper: Record<string, unknown> = await import(`ks-utility/${sub}`);
    assert.ok(Object.keys(helper).length > 0, sub);
    for (const [name, value] of Object.entries(helper)) {
      assert.equal(root[name], value, `${sub}: ${name}`);
      seen.add(name);
    }
  }
  assert.deepEqual(Object.keys(root).filter((n) => !seen.has(n)), []);
});
