import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import {
  dialogView,
  mountUpdatesSection,
  sectionView,
  showUpdateDialog,
  type DomDialog,
  type DomDocument,
  type DomElement,
  type DomEvent,
  type UpdatesDriver,
  type UpdatesState,
} from "../src/updatesSection.ts";

// A small fake DOM: just what the component uses.
class Fake implements DomDialog {
  tag: string;
  textContent: string | null = "";
  className = "";
  hidden = false;
  disabled = false;
  checked = false;
  open = false;
  type?: string;
  id?: string;
  htmlFor?: string;
  attrs = new Map<string, string>();
  children: Fake[] = [];
  parent: Fake | null = null;
  listeners = new Map<string, Array<(e: DomEvent) => void>>();
  focused = false;
  doc: FakeDoc;
  constructor(tag: string, doc: FakeDoc) {
    this.tag = tag;
    this.doc = doc;
  }
  setAttribute(n: string, v: string) {
    this.attrs.set(n, v);
  }
  getAttribute(n: string) {
    return this.attrs.get(n) ?? null;
  }
  append(...nodes: DomElement[]) {
    for (const n of nodes as Fake[]) {
      n.parent = this;
      this.children.push(n);
    }
  }
  addEventListener(t: string, l: (e: DomEvent) => void) {
    this.listeners.set(t, [...(this.listeners.get(t) ?? []), l]);
  }
  fire(t: string): { prevented: boolean } {
    let prevented = false;
    for (const l of this.listeners.get(t) ?? []) l({ preventDefault: () => (prevented = true) });
    return { prevented };
  }
  click() {
    if (!this.disabled) this.fire("click");
  }
  focus() {
    this.doc.active = this;
    this.focused = true;
  }
  remove() {
    if (this.parent) this.parent.children = this.parent.children.filter((c) => c !== this);
    this.parent = null;
  }
  showModal() {
    this.open = true;
    this.doc.modal = this;
  }
  close() {
    this.open = false;
  }
  find(cls: string): Fake {
    const hit = this.all().find((e) => e.className.split(" ").includes(cls));
    assert.ok(hit, `no .${cls}`);
    return hit;
  }
  all(): Fake[] {
    return this.children.flatMap((c) => [c, ...c.all()]);
  }
  text(): string {
    return [this.textContent ?? "", ...this.children.map((c) => c.text())].join("|");
  }
}
class FakeDoc implements DomDocument {
  body: Fake = new Fake("body", this);
  active: Fake | null = null;
  modal: Fake | null = null;
  createElement(tag: string): DomElement {
    return new Fake(tag, this);
  }
}

const strings: Record<string, string> = {
  "common.appUpdate.title": "Updates",
  "common.appUpdate.version": "Version {version}",
  "common.appUpdate.auto": "Check for updates automatically",
  "common.appUpdate.checkButton": "Check for updates",
  "common.appUpdate.checking": "Checking…",
  "common.appUpdate.upToDateShort": "Up to date",
  "common.appUpdate.availableShort": "Update available (v{version})",
  "common.appUpdate.couldNotCheck": "Couldn't check",
  "common.appUpdate.checkBusy": "Update check is temporarily busy — try again in a few minutes",
  "common.appUpdate.popupTitle": "Version {version} is available",
  "common.appUpdate.whatsNew": "What's new",
  "common.appUpdate.releaseNotes": "Release notes",
  "common.appUpdate.notNow": "Not now",
  "common.appUpdate.install": "Install",
  "common.appUpdate.progress": "Downloading… {percent}%",
  "common.appUpdate.rolledBack": "Version {version} could not start, so the previous version was kept.",
  "common.appUpdate.dismiss": "Dismiss",
  "common.appUpdate.refused": "This update could not be verified, so nothing was installed.",
  "common.appUpdate.openedWindows": "The installer is starting.",
};
const t = (key: string, params: Record<string, unknown> = {}) =>
  (strings[key] ?? key).replace(/\{(\w+)\}/g, (_, k) => String(params[k]));

const base = (): UpdatesState => ({ version: "1.17.1", automatic: false, status: "idle", update: null, progress: null, message: null, rolledBack: null });

function fakeDriver(initial: Partial<UpdatesState> = {}) {
  let state: UpdatesState = { ...base(), ...initial };
  const listeners = new Set<() => void>();
  const calls: string[] = [];
  const set = (patch: Partial<UpdatesState>) => {
    state = { ...state, ...patch };
    for (const l of [...listeners]) l();
  };
  const driver: UpdatesDriver & { calls: string[]; set: typeof set; onCheck?: () => void } = {
    calls,
    set,
    getState: () => state,
    subscribe: (l) => (listeners.add(l), () => listeners.delete(l)),
    setAutomatic: (on) => void (calls.push(`auto:${on}`), set({ automatic: on })),
    checkNow: () => {
      calls.push("check");
      driver.onCheck?.();
    },
    install: () => void calls.push("install"),
    notNow: () => void calls.push("notNow"),
    openNotes: () => void calls.push("notes"),
    openStorePage: () => void calls.push("store"),
    dismissRolledBack: () => void (calls.push("dismissRolledBack"), set({ rolledBack: null })),
  };
  return driver;
}

const update = { version: "1.18.0", summary: ["Sound", "<b>x</b>"] };

test("sectionView: default state, switch off, nothing offered", () => {
  const v = sectionView(base(), { t });
  assert.deepEqual(v.switch, { label: "Check for updates automatically", checked: false });
  assert.equal(v.versionLine, "Version 1.17.1");
  assert.equal(v.title, "Updates");
  assert.deepEqual(v.button, { label: "Check for updates", disabled: false });
  assert.equal(v.status.text, "");
  assert.equal(v.available, null);
  assert.equal(v.rolledBack, null);
});

test("sectionView: each status", () => {
  assert.deepEqual(sectionView({ ...base(), status: "checking" }, { t }).button, { label: "Checking…", disabled: true });
  assert.equal(sectionView({ ...base(), status: "upToDate" }, { t }).status.text, "Up to date");
  const failed = sectionView({ ...base(), status: "couldNotCheck" }, { t });
  assert.deepEqual(failed.status, { text: "Couldn't check", kind: "failure" });
  const busy = sectionView({ ...base(), status: "busy" }, { t });
  assert.deepEqual(busy.status, { text: "Update check is temporarily busy — try again in a few minutes", kind: "failure" });
  const found = sectionView({ ...base(), status: "available", update }, { t });
  assert.equal(found.available, "Update available (v1.18.0)");
  const rolled = sectionView({ ...base(), rolledBack: "1.18.0" }, { t });
  assert.equal(rolled.rolledBack?.text, "Version 1.18.0 could not start, so the previous version was kept.");
});

test("sectionView: offline has no switch, no update, no status", () => {
  const v = sectionView({ ...base(), status: "available", update, automatic: true }, { t, offline: true });
  assert.equal(v.switch, null);
  assert.equal(v.available, null);
  assert.equal(v.status.text, "");
  assert.equal(v.button.label, "Check for updates");
});

test("dialogView: texts, bullets, focus on Not now, progress and failure", () => {
  assert.equal(dialogView(base(), { t }), null);
  const v = dialogView({ ...base(), update }, { t })!;
  assert.equal(v.title, "Version 1.18.0 is available");
  assert.deepEqual(v.items, ["Sound", "<b>x</b>"], "kept as plain text");
  assert.equal(v.focus, "notNow");
  assert.equal(v.progress, null);
  assert.equal(v.failure, null);
  const busy = dialogView({ ...base(), update, progress: 41.6 }, { t })!;
  assert.equal(busy.progress, "Downloading… 42%");
  assert.ok(busy.install.disabled && busy.notNow.disabled);
  assert.equal(dialogView({ ...base(), update, progress: 250 }, { t })!.progress, "Downloading… 100%");
  const bad = dialogView({ ...base(), update, message: { key: "common.appUpdate.refused", failure: true } }, { t })!;
  assert.equal(bad.failure, "This update could not be verified, so nothing was installed.");
  const note = dialogView({ ...base(), update, message: { key: "common.appUpdate.openedWindows", failure: false } }, { t })!;
  assert.equal(note.failure, null);
});

test("the section: switch off by default, change goes to the driver", () => {
  const doc = new FakeDoc();
  const host = new Fake("div", doc);
  const driver = fakeDriver();
  mountUpdatesSection(host, driver, { t, document: doc });
  const box = host.find("ks-update-switch");
  assert.equal(box.checked, false);
  assert.equal(box.getAttribute("role"), "switch");
  assert.equal(host.find("ks-update-auto-label").htmlFor, box.id);
  assert.equal(host.find("ks-update-auto-label").textContent, "Check for updates automatically");
  box.checked = true;
  box.fire("change");
  assert.deepEqual(driver.calls, ["auto:true"]);
  assert.equal(host.find("ks-update-status").getAttribute("role"), "status");
  assert.ok(host.find("ks-update-available").hidden);
  assert.ok(host.find("ks-update-rolled-back").hidden);
  assert.equal(driver.getState().automatic, true);
});

test("a manual check that finds an update opens the pop-up; Not now keeps the update in Settings", async () => {
  const doc = new FakeDoc();
  const host = new Fake("div", doc);
  const driver = fakeDriver();
  driver.onCheck = () => driver.set({ status: "available", update });
  mountUpdatesSection(host, driver, { t, document: doc });
  host.find("ks-update-check").click();
  await new Promise((r) => setImmediate(r));
  const dlg = doc.body.find("ks-update-dialog") as Fake;
  assert.ok(dlg.open);
  assert.equal(doc.modal, dlg);
  assert.equal(doc.active, dlg.find("ks-update-not-now"), "focus starts on Not now");
  assert.equal(dlg.find("ks-update-dialog-title").textContent, "Version 1.18.0 is available");
  const items = dlg.find("ks-update-items").children;
  assert.deepEqual(items.map((i) => i.textContent), ["Sound", "<b>x</b>"]);
  assert.equal(host.find("ks-update-available").textContent, "Update available (v1.18.0)");
  dlg.find("ks-update-not-now").click();
  assert.deepEqual(driver.calls, ["check", "notNow"]);
  assert.equal(doc.body.children.length, 0, "the pop-up is gone");
  assert.equal(host.find("ks-update-available").hidden, false, "Settings still shows it");
  // tapping it opens the pop-up again
  host.find("ks-update-available").click();
  assert.equal(doc.body.children.length, 1);
});

test("a manual check without an update opens no pop-up", async () => {
  const doc = new FakeDoc();
  const host = new Fake("div", doc);
  const driver = fakeDriver();
  driver.onCheck = () => driver.set({ status: "upToDate" });
  mountUpdatesSection(host, driver, { t, document: doc });
  host.find("ks-update-check").click();
  await new Promise((r) => setImmediate(r));
  assert.equal(doc.body.children.length, 0);
  assert.equal(host.find("ks-update-status").textContent, "Up to date");
});

test("the pop-up: Escape is Not now, Install and Release notes go to the driver, progress locks it", () => {
  const doc = new FakeDoc();
  const driver = fakeDriver({ update });
  const handle = showUpdateDialog(driver, { t, document: doc });
  const dlg = handle.element as Fake;
  dlg.find("ks-update-notes").click();
  dlg.find("ks-update-install").click();
  assert.deepEqual(driver.calls, ["notes", "install"]);
  driver.set({ progress: 10 });
  assert.equal(dlg.find("ks-update-progress").textContent, "Downloading… 10%");
  assert.equal(dlg.find("ks-update-install").disabled, true);
  assert.equal(dlg.fire("cancel").prevented, true);
  assert.deepEqual(driver.calls, ["notes", "install"], "Escape during a download does nothing");
  driver.set({ progress: null, message: { key: "common.appUpdate.refused", failure: true } });
  assert.equal(dlg.find("ks-update-failure").textContent, "This update could not be verified, so nothing was installed.");
  assert.equal(dlg.find("ks-update-failure").getAttribute("role"), "alert");
  assert.equal(dlg.find("ks-update-install").disabled, false, "can be tried again");
  const esc = dlg.fire("cancel");
  assert.equal(esc.prevented, true, "the browser does not close it by itself");
  assert.equal(driver.calls.at(-1), "notNow");
  assert.equal(doc.body.children.length, 0);
});

test("the pop-up closes when the update is gone; never shows HTML", async () => {
  const doc = new FakeDoc();
  const driver = fakeDriver({ update });
  const handle = showUpdateDialog(driver, { t, document: doc });
  driver.set({ update: null });
  await handle.closed;
  assert.equal(doc.body.children.length, 0);
  assert.equal(driver.calls.length, 0, "closing by state calls no driver method");
  const none = fakeDriver();
  const h2 = showUpdateDialog(none, { t, document: doc });
  await h2.closed;
  assert.equal(doc.body.children.length, 0, "no update, no pop-up");
});

test("offline mode: no switch, the button opens the store page, no pop-up", async () => {
  const doc = new FakeDoc();
  const host = new Fake("div", doc);
  const driver = fakeDriver({ status: "available", update });
  mountUpdatesSection(host, driver, { t, document: doc, offline: true });
  assert.ok(host.find("ks-update-auto").hidden);
  assert.ok(host.find("ks-update-available").hidden);
  host.find("ks-update-check").click();
  await new Promise((r) => setImmediate(r));
  assert.deepEqual(driver.calls, ["store"], "no check, no request");
  assert.equal(doc.body.children.length, 0);
});

test("the rolled-back notice shows until dismissed", () => {
  const doc = new FakeDoc();
  const host = new Fake("div", doc);
  const driver = fakeDriver({ rolledBack: "1.18.0" });
  mountUpdatesSection(host, driver, { t, document: doc });
  const box = host.find("ks-update-rolled-back");
  assert.equal(box.hidden, false);
  assert.equal(host.find("ks-update-rolled-back-text").textContent, "Version 1.18.0 could not start, so the previous version was kept.");
  host.find("ks-update-dismiss").click();
  assert.deepEqual(driver.calls, ["dismissRolledBack"]);
  assert.equal(box.hidden, true);
});

test("destroy removes the section and stops listening", () => {
  const doc = new FakeDoc();
  const host = new Fake("div", doc);
  const driver = fakeDriver();
  const h = mountUpdatesSection(host, driver, { t, document: doc });
  h.destroy();
  assert.equal(host.children.length, 0);
  driver.set({ status: "checking" });
});

// issue: KU-082
test("the page's document is cast through unknown, so apps with the DOM types compile", () => {
  const source = readFileSync(new URL("../src/updatesSection.ts", import.meta.url), "utf8");
  assert.match(source, /globalThis as unknown as \{ document\?: DomDocument \}/);
});
