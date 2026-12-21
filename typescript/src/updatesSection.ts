// The Updates section of Settings and the update pop-up for the Tauri apps (specs/app-update.md,
// D67, section 5). Framework-free and dependency-free: plain DOM, `textContent` only, never
// `innerHTML`. The app implements `UpdatesDriver` (it reads the manifest and installs in Rust)
// and gives a `t(key, params)` with the `common.appUpdate.*` texts.
//
// Style hooks: class names `ks-update-*`; the component sets no colours. In a stylesheet use the
// tokens of DESIGN.md section 3 (`--color-text`, `--color-surface`, `--color-accent`,
// `--color-focus`, `--space-*`, `--radius`, `--touch`). Every control keeps the browser's focus
// ring unless the app styles `:focus-visible`.
import type { Params } from "./lang/catalog.ts";

/** A text by catalogue key, as the app's `t` fills it. */
export interface UpdatesNote {
  key: string;
  params?: Params;
}

/** A line under the pop-up or the section: `failure` is an error (announced at once), otherwise a plain note. */
export interface UpdatesMessage extends UpdatesNote {
  failure: boolean;
}

/** What the section and the pop-up show; the app owns it and says when it changes. */
export interface UpdatesState {
  /** The running version, without a `v`. */
  version: string;
  /** The "Check for updates automatically" switch. OFF by default. */
  automatic: boolean;
  /** "busy": the servers refused for now (`403`, `429`; D73): "Update check is temporarily busy", never the number. */
  status: "idle" | "checking" | "upToDate" | "available" | "couldNotCheck" | "busy";
  /** A newer version found; stays set until it is installed. */
  update: { version: string; summary: string[] } | null;
  /** Download progress 0 to 100 while installing; null when nothing is installing. */
  progress: number | null;
  /** The failure of a check or an install, or a note after the installer started. */
  message: UpdatesMessage | null;
  /** Version that could not start after an update and was rolled back; shown until dismissed. */
  rolledBack: string | null;
}

/** What the app does. Every method may be async; the component never waits for a state change in them. */
export interface UpdatesDriver {
  getState(): UpdatesState;
  /** Calls `listener` after each change; returns the function that stops it. */
  subscribe(listener: () => void): () => void;
  setAutomatic(on: boolean): void | Promise<void>;
  /** "Check for updates": ignores both timers. */
  checkNow(): void | Promise<void>;
  /** "Install" in the pop-up: starts the download. */
  install(): void | Promise<void>;
  /** "Not now" (also Escape): keeps the installed version and stays quiet until the next automatic check. */
  notNow(): void | Promise<void>;
  /** "Release notes": opens the notes page in the browser. */
  openNotes(): void | Promise<void>;
  /** Offline mode: opens the app's store page in the browser. */
  openStorePage(): void | Promise<void>;
  /** The rolled-back notice was read. */
  dismissRolledBack(): void | Promise<void>;
}

export interface UpdatesOptions {
  /** Looks a text up, for example `createTranslator(language, common)`. */
  t: (key: string, params?: Params) => string;
  /** Kavach Vault, Dhan Khata: no switch, the button opens the store page, no pop-up, no request. */
  offline?: boolean;
  /** The document to build in; defaults to the global one. */
  document?: DomDocument;
}

// The few DOM members used, so a test can pass a small fake and no DOM library is needed.
export interface DomElement {
  textContent: string | null;
  className: string;
  hidden: boolean;
  disabled?: boolean;
  checked?: boolean;
  type?: string;
  id?: string;
  htmlFor?: string;
  setAttribute(name: string, value: string): void;
  getAttribute(name: string): string | null;
  append(...nodes: DomElement[]): void;
  addEventListener(type: string, listener: (event: DomEvent) => void): void;
  focus(): void;
  remove(): void;
}
export interface DomEvent {
  preventDefault(): void;
  target?: unknown;
}
export interface DomDialog extends DomElement {
  open?: boolean;
  showModal(): void;
  close(): void;
}
export interface DomDocument {
  createElement(tag: string): DomElement;
  body: DomElement;
}

// ---------- state to view (pure) ----------

export interface SectionView {
  title: string;
  versionLine: string;
  /** null in offline mode. */
  switch: { label: string; checked: boolean } | null;
  button: { label: string; disabled: boolean };
  /** The result next to the button (`role="status"`); empty text when there is none. */
  status: { text: string; kind: "none" | "result" | "failure" };
  /** "Update available (vX.Y.Z)", which opens the pop-up; null when none, and always in offline mode. */
  available: string | null;
  rolledBack: { text: string; dismiss: string } | null;
  /** A line after the installer started. */
  message: { text: string; failure: boolean } | null;
}

export interface DialogView {
  title: string;
  whatsNew: string;
  /** Plain text, one bullet each; the list is hidden when empty. */
  items: string[];
  releaseNotes: string;
  notNow: { label: string; disabled: boolean };
  install: { label: string; disabled: boolean };
  progress: string | null;
  failure: string | null;
  /** The control that has focus when the pop-up opens: Not now, so a stray press never installs. */
  focus: "notNow";
}

export function sectionView(state: UpdatesState, options: Pick<UpdatesOptions, "t" | "offline">): SectionView {
  const { t } = options;
  const offline = options.offline === true;
  const checking = !offline && state.status === "checking";
  let status: SectionView["status"] = { text: "", kind: "none" };
  if (checking) status = { text: t("common.appUpdate.checking"), kind: "result" };
  else if (!offline && state.status === "upToDate") status = { text: t("common.appUpdate.upToDateShort"), kind: "result" };
  else if (!offline && state.status === "couldNotCheck") status = { text: t("common.appUpdate.couldNotCheck"), kind: "failure" };
  else if (!offline && state.status === "busy") status = { text: t("common.appUpdate.checkBusy"), kind: "failure" };
  const update = offline ? null : state.update;
  const note = !offline && state.message ? { text: t(state.message.key, state.message.params), failure: state.message.failure } : null;
  return {
    title: t("common.appUpdate.title"),
    versionLine: t("common.appUpdate.version", { version: state.version }),
    switch: offline ? null : { label: t("common.appUpdate.auto"), checked: state.automatic },
    button: { label: checking ? t("common.appUpdate.checking") : t("common.appUpdate.checkButton"), disabled: checking || state.progress !== null },
    status,
    available: update ? t("common.appUpdate.availableShort", { version: update.version }) : null,
    rolledBack: state.rolledBack ? { text: t("common.appUpdate.rolledBack", { version: state.rolledBack }), dismiss: t("common.appUpdate.dismiss") } : null,
    message: note,
  };
}

/** The pop-up for `state.update`; null when there is no update (the pop-up closes). */
export function dialogView(state: UpdatesState, options: Pick<UpdatesOptions, "t">): DialogView | null {
  const { t } = options;
  const update = state.update;
  if (!update) return null;
  const busy = state.progress !== null;
  const percent = busy ? Math.round(Math.min(100, Math.max(0, Number.isFinite(state.progress) ? (state.progress as number) : 0))) : 0;
  return {
    title: t("common.appUpdate.popupTitle", { version: update.version }),
    whatsNew: t("common.appUpdate.whatsNew"),
    items: update.summary,
    releaseNotes: t("common.appUpdate.releaseNotes"),
    notNow: { label: t("common.appUpdate.notNow"), disabled: busy },
    install: { label: t("common.appUpdate.install"), disabled: busy },
    progress: busy ? t("common.appUpdate.progress", { percent }) : null,
    failure: state.message?.failure ? t(state.message.key, state.message.params) : null,
    focus: "notNow",
  };
}

// ---------- DOM ----------

function globalDocument(): DomDocument {
  const d = (globalThis as unknown as { document?: DomDocument }).document;
  if (!d) throw new Error("no document: pass options.document");
  return d;
}

function make(doc: DomDocument, tag: string, className: string, text?: string): DomElement {
  const el = doc.createElement(tag);
  el.className = className;
  if (text !== undefined) el.textContent = text;
  return el;
}

let counter = 0;

function button(doc: DomDocument, className: string, onClick: () => void): DomElement {
  const b = make(doc, "button", className);
  b.type = "button";
  b.addEventListener("click", onClick);
  return b;
}

export interface UpdatesSectionHandle {
  /** Removes the section and stops listening. */
  destroy(): void;
}

/**
 * Builds the Updates section into `host`: title, version, the switch (OFF until the person turns
 * it on), "Check for updates", the result, "Update available (vX.Y.Z)" and the rolled-back
 * notice. After a manual check that finds an update, the pop-up opens by itself. In offline mode
 * there is no switch and the button calls `driver.openStorePage()`.
 */
export function mountUpdatesSection(host: DomElement, driver: UpdatesDriver, options: UpdatesOptions): UpdatesSectionHandle {
  const doc = options.document ?? globalDocument();
  const offline = options.offline === true;
  const id = `ks-update-${++counter}`;
  let dialog: UpdateDialogHandle | null = null;
  const openDialog = () => {
    if (offline || dialog?.isOpen()) return;
    dialog = showUpdateDialog(driver, options);
  };

  const root = make(doc, "section", "ks-update-section");
  root.setAttribute("aria-labelledby", `${id}-title`);
  const title = make(doc, "h2", "ks-update-title");
  title.id = `${id}-title`;
  const version = make(doc, "p", "ks-update-version");

  const row = make(doc, "div", "ks-update-auto");
  const box = make(doc, "input", "ks-update-switch");
  box.type = "checkbox";
  box.id = `${id}-auto`;
  box.setAttribute("role", "switch");
  const label = make(doc, "label", "ks-update-auto-label");
  label.htmlFor = box.id;
  box.addEventListener("change", () => void driver.setAutomatic(box.checked === true));
  row.append(box, label);

  const actions = make(doc, "div", "ks-update-actions");
  const check = button(doc, "ks-update-check", () => {
    if (offline) return void driver.openStorePage();
    void (async () => {
      await driver.checkNow();
      if (driver.getState().status === "available") openDialog();
    })();
  });
  const status = make(doc, "span", "ks-update-status");
  status.setAttribute("role", "status");
  const available = button(doc, "ks-update-available", openDialog);
  actions.append(check, status, available);

  const message = make(doc, "p", "ks-update-message");
  message.setAttribute("role", "status");
  const rolled = make(doc, "div", "ks-update-rolled-back");
  rolled.setAttribute("role", "status");
  const rolledText = make(doc, "span", "ks-update-rolled-back-text");
  const rolledDismiss = button(doc, "ks-update-dismiss", () => void driver.dismissRolledBack());
  rolled.append(rolledText, rolledDismiss);

  root.append(title, version, row, actions, message, rolled);
  host.append(root);

  const render = () => {
    const v = sectionView(driver.getState(), options);
    title.textContent = v.title;
    version.textContent = v.versionLine;
    row.hidden = v.switch === null;
    if (v.switch) {
      label.textContent = v.switch.label;
      box.checked = v.switch.checked;
    }
    check.textContent = v.button.label;
    check.disabled = v.button.disabled;
    status.textContent = v.status.text;
    status.className = `ks-update-status${v.status.kind === "failure" ? " ks-update-status-failure" : ""}`;
    available.hidden = v.available === null;
    available.textContent = v.available ?? "";
    message.hidden = v.message === null;
    message.textContent = v.message?.text ?? "";
    message.className = `ks-update-message${v.message?.failure ? " ks-update-message-failure" : ""}`;
    rolled.hidden = v.rolledBack === null;
    rolledText.textContent = v.rolledBack?.text ?? "";
    rolledDismiss.textContent = v.rolledBack?.dismiss ?? "";
  };
  render();
  const stop = driver.subscribe(render);
  return {
    destroy() {
      stop();
      dialog?.close();
      root.remove();
    },
  };
}

export interface UpdateDialogHandle {
  /** Closes the pop-up without calling the driver. */
  close(): void;
  /** False once the pop-up has closed. */
  isOpen(): boolean;
  /** Resolves when the pop-up has closed (Not now, Escape, or no update left). */
  closed: Promise<void>;
  /** The `<dialog>`, for an app that wants to style it. */
  element: DomElement;
}

/**
 * The pop-up (a native `<dialog>` opened with `showModal`): "Version X is available", "What's
 * new" with the summary as bullets of plain text, a "Release notes" link through the driver,
 * "Not now" and "Install". Focus starts on Not now. Install shows a progress line and a failure
 * shows its line; both stay in the pop-up. Escape is Not now, except while a download runs.
 * Not now closes it (the state keeps the update, so Settings still shows it); it also closes when the update is gone from the state. Never opens in offline mode or without an update.
 */
export function showUpdateDialog(driver: UpdatesDriver, options: UpdatesOptions): UpdateDialogHandle {
  const doc = options.document ?? globalDocument();
  const id = `ks-update-${++counter}`;
  const dlg = make(doc, "dialog", "ks-update-dialog") as DomDialog;
  dlg.setAttribute("aria-labelledby", `${id}-title`);
  const title = make(doc, "h2", "ks-update-dialog-title");
  title.id = `${id}-title`;
  const whatsNew = make(doc, "h3", "ks-update-whats-new");
  const list = make(doc, "ul", "ks-update-items");
  const notes = button(doc, "ks-update-notes", () => void driver.openNotes());
  const progress = make(doc, "p", "ks-update-progress");
  progress.setAttribute("role", "status");
  const failure = make(doc, "p", "ks-update-failure");
  failure.setAttribute("role", "alert");
  const buttons = make(doc, "div", "ks-update-buttons");
  const dismiss = () => {
    void driver.notNow();
    finish();
  };
  const notNow = button(doc, "ks-update-not-now", dismiss);
  const install = button(doc, "ks-update-install", () => void driver.install());
  buttons.append(notNow, install);
  dlg.append(title, whatsNew, list, notes, progress, failure, buttons);

  let done = false;
  let resolve!: () => void;
  const closed = new Promise<void>((r) => (resolve = r));
  let stop = () => {};
  const finish = () => {
    if (done) return;
    done = true;
    stop();
    if (dlg.open !== false) dlg.close();
    dlg.remove();
    resolve();
  };

  const render = () => {
    const v = dialogView(driver.getState(), options);
    if (!v) return finish();
    title.textContent = v.title;
    whatsNew.textContent = v.whatsNew;
    list.hidden = whatsNew.hidden = v.items.length === 0;
    // One <li> per bullet, rebuilt only when the text changes (textContent never parses markup).
    const key = v.items.join("\u0000");
    if (list.getAttribute("data-key") !== key) {
      list.textContent = "";
      for (const item of v.items) list.append(make(doc, "li", "ks-update-item", item));
      list.setAttribute("data-key", key);
    }
    notes.textContent = v.releaseNotes;
    notNow.textContent = v.notNow.label;
    notNow.disabled = v.notNow.disabled;
    install.textContent = v.install.label;
    install.disabled = v.install.disabled;
    progress.hidden = v.progress === null;
    progress.textContent = v.progress ?? "";
    failure.hidden = v.failure === null;
    failure.textContent = v.failure ?? "";
  };

  // Escape: the browser would close the dialog by itself; the driver decides instead.
  dlg.addEventListener("cancel", (e) => {
    e.preventDefault();
    if (driver.getState().progress === null) dismiss();
  });
  doc.body.append(dlg);
  render();
  if (!done) {
    stop = driver.subscribe(render);
    dlg.showModal();
    notNow.focus();
  }
  return { close: finish, isOpen: () => !done, closed, element: dlg };
}
