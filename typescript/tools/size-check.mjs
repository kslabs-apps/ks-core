#!/usr/bin/env node
// The size budget (specs/release-workflow.md, "Size budgets"): each release file against the
// figure the app records. Node's standard library only.
//
//   node size-check.mjs <budgets.json> <files dir>
//
// The file holds "budgets": {"androidApk": <bytes>, "googleTvApk", "macosArm64Dmg",
// "windowsMsi", "windowsSetupExe"}; with several desktop apps, the app's file infix before
// the key ("server:windowsMsi"). A file more than 5% over its figure is a problem.

import { readFileSync, readdirSync, realpathSync, statSync } from "node:fs";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

export const TOLERANCE = 0.05;

/** The budget key of a release file, or null for a file that has none (an AAB, an unsigned one). */
export function budgetKey(name) {
  const n = name.toLowerCase().replace(/-unsigned(?=\.apk$)/, "");
  const desktop = /(?:-v\d+\.\d+\.\d+|\+[0-9a-f]{7,})(?:-([a-z0-9-]+?))?-(macos-arm64\.dmg|windows-x64\.msi|windows-x64-setup\.exe)$/.exec(n);
  if (desktop) {
    const kind = desktop[2] === "macos-arm64.dmg" ? "macosArm64Dmg" : desktop[2] === "windows-x64.msi" ? "windowsMsi" : "windowsSetupExe";
    return `${desktop[1] ? `${desktop[1]}:` : ""}${kind}`;
  }
  if (n.endsWith("-google-tv.apk")) return "googleTvApk";
  if (n.endsWith(".apk")) return "androidApk";
  return null;
}

/** `files`: [{name, size}]. Returns the table's rows, the problems and what has no figure. */
export function sizeCheck(text, files) {
  let budgets;
  try { budgets = JSON.parse(text).budgets; } catch (e) { return { rows: [], problems: [`the size budgets are not valid JSON: ${e.message}`], unset: [] }; }
  if (!budgets || typeof budgets !== "object" || Array.isArray(budgets)) return { rows: [], problems: ['the size budgets file has no "budgets" object'], unset: [] };
  const rows = [];
  const problems = [];
  const unset = [];
  for (const [k, v] of Object.entries(budgets)) {
    if (!/^([a-z0-9-]+:)?(androidApk|googleTvApk|macosArm64Dmg|windowsMsi|windowsSetupExe)$/.test(k)) problems.push(`budgets: "${k}" is not a key the check knows`);
    else if (!Number.isInteger(v) || v <= 0) problems.push(`budgets: "${k}" is a size in bytes`);
  }
  for (const { name, size } of files) {
    const key = budgetKey(name);
    if (!key) continue;
    const budget = budgets[key];
    if (!Number.isInteger(budget) || budget <= 0) { unset.push(`${name} (${key}: ${size})`); continue; }
    const change = (size - budget) / budget;
    rows.push({ name, key, size, budget, change });
    if (change > TOLERANCE) problems.push(`${name} is ${size} bytes, ${(change * 100).toFixed(1)}% over its budget of ${budget} (${key}); make it smaller, or say why in the commit and update the figure`);
  }
  return { rows, problems, unset };
}

if (process.argv[1] && realpathSync(fileURLToPath(import.meta.url)) === realpathSync(process.argv[1])) {
  const [file, dir] = process.argv.slice(2);
  if (!file || !dir) { console.error("usage: size-check.mjs <budgets.json> <files dir>"); process.exit(2); }
  let text = "";
  try { text = readFileSync(file, "utf8"); } catch { console.error(`::error::no size budgets file ${file}`); process.exit(1); }
  const files = readdirSync(dir).map((name) => ({ name, size: statSync(join(dir, name)).size }));
  const { rows, problems, unset } = sizeCheck(text, files);
  console.log("| File | Bytes | Budget | Change |\n|---|---|---|---|");
  for (const r of rows) console.log(`| ${r.name} | ${r.size} | ${r.budget} | ${r.change >= 0 ? "+" : ""}${(r.change * 100).toFixed(1)}% |`);
  for (const u of unset) console.error(`::notice::no size budget yet: ${u}`);
  for (const p of problems) console.error(`::error::${p}`);
  process.exit(problems.length ? 1 : 0);
}
