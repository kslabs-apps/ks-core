// The System, Light and Dark choice (specs/plan-theme.md): mode only, never colours. Each app
// keeps its own light and dark palettes, as CSS variables under `[data-theme="light|dark"]`.
// Standard library only; the words are the catalogue's `common.theme.*` keys.

/** Which of an app's two palettes is in use; "system" follows the OS and changes with it. */
export type ThemeMode = "system" | "light" | "dark";

/** The three choices, in the order they are listed (radio buttons or a segmented control, never a toggle). */
export const THEME_MODES: readonly ThemeMode[] = ["system", "light", "dark"];

/** The mode `stored` names (case and surrounding spaces ignored); "system" for a missing or unknown value. */
export function parseThemeMode(stored: unknown): ThemeMode {
  const value = typeof stored === "string" ? stored.trim().toLowerCase() : "";
  return THEME_MODES.find((m) => m === value) ?? "system";
}

/** Whether the app draws its dark palette; `systemIsDark` is what the system says now. */
export function isDarkTheme(mode: ThemeMode, systemIsDark: boolean): boolean {
  return mode === "system" ? systemIsDark : mode === "dark";
}

/** The part of `matchMedia`'s answer the store reads. */
export interface MediaQueryListLike {
  matches: boolean;
  addEventListener(type: "change", listener: (event: { matches: boolean }) => void): void;
  removeEventListener(type: "change", listener: (event: { matches: boolean }) => void): void;
}

/** The remembered choice and the live system follow, headless like `UpdateDriver`: the app builds the control. */
export interface ThemeStore {
  mode(): ThemeMode;
  /** Whether the app draws its dark palette now. */
  isDark(): boolean;
  /** Applies `mode` at once, saves it and calls the subscribers (only when it changed). */
  set(mode: ThemeMode): void;
  /** Called on a choice or, while the mode is "system", on an OS change; returns a function that stops it. */
  subscribe(listener: () => void): () => void;
}

export interface ThemeStoreOptions {
  /** The stored text, or null/undefined when none. */
  load(): string | null | undefined;
  save(stored: string): void;
  /** Defaults to the page's `matchMedia`; without one the system counts as light. */
  matchMedia?: (query: string) => MediaQueryListLike;
}

export function createThemeStore(options: ThemeStoreOptions): ThemeStore {
  const matchMedia = options.matchMedia ?? (globalThis as { matchMedia?: (q: string) => MediaQueryListLike }).matchMedia?.bind(globalThis);
  const query = matchMedia?.("(prefers-color-scheme: dark)");
  let mode = parseThemeMode(options.load());
  const listeners = new Set<() => void>();
  const tell = () => [...listeners].forEach((l) => l());
  const follow = () => {
    if (mode === "system") tell();
  };
  return {
    mode: () => mode,
    isDark: () => isDarkTheme(mode, query?.matches ?? false),
    set(next) {
      if (next === mode) return;
      mode = next;
      options.save(next);
      tell();
    },
    subscribe(listener) {
      if (listeners.size === 0) query?.addEventListener("change", follow);
      listeners.add(listener);
      return () => {
        listeners.delete(listener);
        if (listeners.size === 0) query?.removeEventListener("change", follow);
      };
    },
  };
}

/** The part of an element `applyTheme` writes: `data-theme` and CSS `color-scheme`. */
export interface ThemeRoot {
  setAttribute(name: string, value: string): void;
  style: { colorScheme: string };
}

/**
 * Optional helper: keeps `data-theme="light|dark"` and CSS `color-scheme` on `root` (the page's
 * `<html>`) in step with `store`. Returns a function that stops it.
 */
export function applyTheme(
  store: ThemeStore,
  root: ThemeRoot = (globalThis as { document?: { documentElement: ThemeRoot } }).document!.documentElement,
): () => void {
  const apply = () => {
    const theme = store.isDark() ? "dark" : "light";
    root.setAttribute("data-theme", theme);
    root.style.colorScheme = theme;
  };
  apply();
  return store.subscribe(apply);
}
