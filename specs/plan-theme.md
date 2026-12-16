---
type: Plan
title: Theme mode
description: Approved plan: ks-utility owns the theme logic (System, Light, Dark), the live system follow and the shared text in Kotlin, TypeScript and Rust; each app builds its own control, always in Settings, then Appearance, then Theme, and owns its colours.
tags: [theme, dark-mode, settings, plan]
---

# Theme mode

**Status:** approved by the owner, 2026-12-04, with the split below (the owner: the logic comes from ks-utility, each app builds its own interface, in Settings, then Appearance, then Theme). Implemented on `dev`, untagged (2026-12-04): Kotlin module `utility-theme`, `typescript/src/theme.ts` (subpath `ks-utility/theme`), Rust `theme`, and the four `common.theme.*` keys; the Hindi words are marked owner review in the [Hindi style guide](hindi-style.md).

## The rule (same shape as the language rule)
- Three choices: **System default** (the starting value), **Light** and **Dark**.
- System default follows the OS and changes with it while the app runs, without a restart.
- A choice applies at once and is remembered per OS user. DEV and PROD keep their own choice.
- Where it goes, in every app (owner, 2026-12-04): **Settings, then Appearance, then Theme**, offering all three choices with the shared labels, never a two-way toggle. Each app builds this control itself, in its own interface style (radio buttons, a segmented control, a TV list).

## Who owns what
| Part | Owner |
|---|---|
| The modes, the stored values, working out light or dark from the mode and the OS, following the OS live | ks-utility |
| The four labels in English and Hindi | ks-utility (catalogue) |
| The control and its kind (always in Settings, then Appearance, then Theme) | each app |
| The colours, applying them, the window title bar | each app |

ks-utility ships no interface for this: no screen, widget or Compose component.

## What ks-utility gives (mode only, never colours)
Each app keeps its own palette, so ks-utility decides only which of the app's two palettes is in use.

- **Kotlin** (new module `utility-theme`, standard library only): `enum class ThemeMode { SYSTEM, LIGHT, DARK }`, `ThemeMode.parse(stored: String?)` (unknown or missing gives `SYSTEM`), `mode.storedValue` (`"system"`, `"light"`, `"dark"`) and `mode.isDark(systemIsDark: Boolean)`. `ThemePreference(load: () -> String?, save: (String) -> Unit)` holds the choice: `mode`, `set(mode)` (saves it), `addListener`/`removeListener`. A Compose app passes `isSystemInDarkTheme()`, which changes with the OS.
- **TypeScript** (`theme.ts`, its own export): the same type and `parse`. `createThemeStore({ load, save, matchMedia? })` is a headless store, like `UpdateDriver`: `mode()`, `isDark()`, `set(mode)` (saves it), `subscribe(fn)` (called on a choice or, while on `system`, on an OS change), returning a function that stops it. `applyTheme(store, root = document.documentElement)` is an optional helper that keeps `data-theme="light|dark"` and CSS `color-scheme` on `root` in step with the store; an app may apply the theme its own way instead.
- **Rust** (`theme` module, standard library only): the same enum, `parse` and `stored_value`, for a Tauri app's settings file. The app sets its window with Tauri's own `set_theme` (`None` for system), so the title bar matches; that call is the app's, not ks-utility's.
- **Catalogue** (`lang/`): `common.theme.title`, `common.theme.system`, `common.theme.light`, `common.theme.dark`, in English and Hindi. The Hindi follows the [Hindi style guide](hindi-style.md) ("Theme थीम" is already there), and its new terms go to the owner for review.

## Per platform
- **Android, Google TV:** Compose `MaterialTheme` with the app's light and dark colour schemes. Google TV apps may stay dark-only. Each app's own spec says which apps do.
- **macOS, Windows (Compose Desktop):** the same, and the Windows title bar follows the mode (known gap in `specs/plan-per-platform.md`).
- **Tauri apps:** CSS variables under `[data-theme]` plus the window's `set_theme`.
- **Chrome extension:** `applyTheme` in its pages.

## Tests
Parse and stored values both ways; `isDark` for all six combinations; `ThemePreference` and `createThemeStore` save the choice and tell listeners; with a fake `matchMedia` the store follows an OS change on `system`, ignores it on a fixed mode, and stops after unsubscribe; `applyTheme` sets the attribute and `color-scheme`; the language-file check covers the four keys.

## Rollout (owner, 2026-12-04)
- **Every app** offers it, through ks-utility. It is a suite rule, in KS-Suite's `CLAUDE.md`.
- **Order:** once ks-utility ships the helpers, the first apps are KS JaiPlayer, KS StreamFlix and KS Download Manager, then the rest as each is next active.
- A `ks-suite-check` rule for it is a later step, proposed once the first three apps carry it.
