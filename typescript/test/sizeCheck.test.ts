// The size budget check (typescript/tools/size-check.mjs).
import { test } from "node:test";
import assert from "node:assert/strict";
// @ts-ignore: a plain JavaScript module
import { budgetKey, sizeCheck } from "../tools/size-check.mjs";

test("each release file has its key", () => {
  for (const [name, key] of [
    ["ks-app-v1.2.0.apk", "androidApk"],
    ["ks-app-dev-1.2.0-dev+abc1234-android.apk", "androidApk"],
    ["ks-app-v1.2.0-google-tv-UNSIGNED.apk", "googleTvApk"],
    ["ks-app-v1.2.0-macos-arm64.dmg", "macosArm64Dmg"],
    ["ks-app-dev-1.2.0-dev+abc1234-windows-x64.msi", "windowsMsi"],
    ["ks-app-v1.2.0-windows-x64-setup.exe", "windowsSetupExe"],
    ["ks-app-dev-1.2.0-dev+abc1234-windows-x64-setup.exe", "windowsSetupExe"],
    ["ks-app-v1.2.0-server-macos-arm64.dmg", "server:macosArm64Dmg"],
    ["ks-app-dev-1.2.0-dev+abc1234-server-windows-x64.msi", "server:windowsMsi"],
    ["ks-app-dev-1.2.0-dev+abc1234-server-windows-x64-setup.exe", "server:windowsSetupExe"],
    ["ks-app-v1.2.0.aab", null],
  ]) assert.equal(budgetKey(name!), key, name!);
});

test("more than 5% over the recorded figure is a problem; a file with no figure is only named", () => {
  const budgets = JSON.stringify({ sizes: {}, budgets: { androidApk: 1000, windowsSetupExe: 4000, "server:windowsMsi": 2000 } });
  const at = (size: number) => sizeCheck(budgets, [{ name: "a-v1.0.0.apk", size }, { name: "a-v1.0.0-macos-arm64.dmg", size: 9 }]);
  assert.deepEqual(at(1050).problems, []);
  assert.match(at(1051).problems.join(), /5\.1% over its budget of 1000/);
  assert.equal(at(1).unset.length, 1);
  assert.deepEqual(sizeCheck(budgets, [{ name: "a-v1.0.0-windows-x64-setup.exe", size: 4200 }]).problems, []);
  assert.match(sizeCheck(budgets, [{ name: "a-v1.0.0-windows-x64-setup.exe", size: 4201 }]).problems.join(), /5\.0% over its budget of 4000 \(windowsSetupExe\)/);
  assert.match(sizeCheck("{}", []).problems.join(), /no "budgets" object/);
  assert.match(sizeCheck("x", []).problems.join(), /not valid JSON/);
  assert.match(sizeCheck('{"budgets": {"apk": 1}}', []).problems.join(), /not a key/);
});
