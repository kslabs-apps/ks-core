import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { THEME_MODES, applyTheme, createThemeStore, isDarkTheme, parseThemeMode, type MediaQueryListLike, type ThemeMode } from "../src/theme.ts";

test("stored values: parse both ways, unknown and missing give the system default", () => {
  assert.deepEqual([...THEME_MODES], ["system", "light", "dark"]);
  for (const mode of THEME_MODES) assert.equal(parseThemeMode(mode), mode);
  for (const bad of [undefined, null, "", " ", "auto", "Black", "dark mode", 0, {}]) assert.equal(parseThemeMode(bad), "system", String(bad));
  assert.equal(parseThemeMode(" DARK "), "dark");
});

test("isDark for all six combinations", () => {
  const table: [ThemeMode, boolean, boolean][] = [
    ["system", false, false], ["system", true, true], ["light", false, false], ["light", true, false], ["dark", false, true], ["dark", true, true],
  ];
  for (const [mode, system, dark] of table) assert.equal(isDarkTheme(mode, system), dark, `${mode} ${system}`);
});

/** A fake page and `matchMedia`, so the OS can change under the test. */
function fake(dark: boolean) {
  const attributes: Record<string, string> = {};
  const root = { setAttribute: (n: string, v: string) => void (attributes[n] = v), style: { colorScheme: "" } };
  const listeners = new Set<(e: { matches: boolean }) => void>();
  const query: MediaQueryListLike & { queries: string[] } = {
    matches: dark,
    queries: [],
    addEventListener: (_t, l) => void listeners.add(l),
    removeEventListener: (_t, l) => void listeners.delete(l),
  };
  const matchMedia = (q: string) => (query.queries.push(q), query);
  const os = (now: boolean) => {
    query.matches = now;
    for (const l of [...listeners]) l({ matches: now });
  };
  return { root, attributes, listeners, matchMedia, os, query };
}

function store(stored: string | null, dark: boolean, f = fake(dark)) {
  const saves: string[] = [];
  const s = createThemeStore({ load: () => stored, save: (v) => saves.push(v), matchMedia: f.matchMedia });
  return { s, saves, f };
}

test("the store starts from what is stored, saves a choice once and tells subscribers", () => {
  const { s, saves } = store("dark", false);
  assert.equal(s.mode(), "dark");
  assert.equal(s.isDark(), true);
  let told = 0;
  const stop = s.subscribe(() => told++);
  s.set("light");
  s.set("light");
  assert.deepEqual(saves, ["light"]);
  assert.equal(told, 1);
  assert.equal(s.isDark(), false);
  stop();
  s.set("system");
  assert.equal(told, 1);
  assert.equal(createThemeStore({ load: () => null, save() {}, matchMedia: fake(false).matchMedia }).mode(), "system");
});

test("system follows the OS while subscribed; a fixed mode ignores it; unsubscribing stops listening", () => {
  const { s, f } = store(null, false);
  let told = 0;
  const stop = s.subscribe(() => told++);
  assert.equal(f.listeners.size, 1);
  f.os(true);
  assert.equal(s.isDark(), true);
  assert.equal(told, 1);
  s.set("light");
  f.os(false);
  f.os(true);
  assert.equal(told, 2, "a choice told once; the OS ignored while fixed");
  assert.equal(s.isDark(), false);
  stop();
  assert.equal(f.listeners.size, 0);
});

test("applyTheme keeps data-theme and color-scheme in step with the store", () => {
  const { s, f } = store(null, false);
  const stop = applyTheme(s, f.root);
  assert.equal(f.attributes["data-theme"], "light");
  assert.equal(f.root.style.colorScheme, "light");
  f.os(true);
  assert.equal(f.attributes["data-theme"], "dark");
  assert.equal(f.root.style.colorScheme, "dark");
  s.set("light");
  assert.equal(f.attributes["data-theme"], "light");
  stop();
  s.set("dark");
  assert.equal(f.attributes["data-theme"], "light", "stopped");
});

test("without matchMedia the system counts as light", () => {
  const s = createThemeStore({ load: () => null, save() {}, matchMedia: undefined });
  assert.equal(s.isDark(), false);
});

test("the catalogue has the four theme keys in English and Hindi", () => {
  for (const lang of ["en", "hi"]) {
    const messages = JSON.parse(readFileSync(new URL(`../../lang/common/${lang}.json`, import.meta.url), "utf8"));
    for (const key of ["title", "system", "light", "dark"]) assert.ok(String(messages[`common.theme.${key}`] ?? "").length > 0, `${lang} common.theme.${key}`);
  }
});
