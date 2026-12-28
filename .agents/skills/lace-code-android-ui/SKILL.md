---
name: lace-code-android-ui
description: Use when working on the Lace Code Android app in Kotlin, including Compose screens, navigation, onboarding, explorer, folder browser, import and share, commands and shortcuts, app lifecycle, notifications, or strings.
---

# Lace Code Android UI

Read `docs/DESIGN.md` before changing anything visible. If the design does not cover a case, follow VS Code. If VS Code depends on hover or right-click, follow the principles at the top of that file.

## Structure

- One activity. State lives in `Workbench` and `HostClient`, which belong to `LaceApp` and outlive the activity. Composables receive values and send commands.
- Each user action is an entry in the command registry: id, title, icon, enabled condition, action. Use VS Code's id when the same command exists, such as `workbench.action.quickOpen`.
- Menus, the palette, shortcuts, and the key row run command ids. They do not call functions directly.
- Colors come from `LaceTheme` by VS Code color id. No `Color(0x…)` outside the theme files.
- The editor and terminal are Android `View`s inside `AndroidView`. Do not recreate them on recomposition.

## Compose traps

- Give tree and tab rows stable keys. Use the path plus the root, not the index.
- Read fast-changing state, such as scroll and drag offsets, in the layout or draw phase.
- Handle insets once at the root with `imePadding` and `systemBars`. Edge-to-edge is always on at targetSdk 36.
- Use `PredictiveBackHandler` or `BackHandler` in this order: keyboard, menu, panel, drawer, leave.
- The app must survive rotation, folding, split screen, and process death. Test with "Don't keep activities".

## Files from other apps

- Import with `OpenMultipleDocuments` and `OpenDocumentTree`. Export with `CreateDocument`. No storage permission.
- Stream content to the host in chunks. Do not load a file into memory.
- Display names from providers are untrusted. Remove path separators and control characters, and reject `.` and `..`.
- Name conflicts offer replace, keep both, or skip, with "apply to all".
- Show progress with cancel for more than one second of work. Cancelling removes the partial file.
- To share a project file, copy it to the app cache and use a `FileProvider`.

## Setup screen

Each state has its own text and button: Termux missing, version too old, permission not asked, permission denied for good (open app settings), `allow-external-apps` off, host start timeout, wrong checksum, no space. Recheck on resume, because the user comes back from Termux or Settings.

A timeout is not proof of a cause. Show what is known, and offer "Copy details".

## Lifecycle

- Save session state and unsaved text as they change. `onDestroy` may never run.
- Do not hold a foreground service for a plain connection. The host lives in Termux.
- Ask for notification permission when the user first starts an agent turn, not at launch.

## Strings

- English in `values`, Indonesian in `values-in`. Add both in the same change.
- Follow "Wording" in `docs/DESIGN.md`. No text built from joined fragments.

## Before pushing

Kotlin does not compile on this phone. Check each new API against current documentation (Context7 or the source), and check every import and nullable type in the diff. Put pure logic in classes that JVM tests can reach.

Check each screen at 360dp wide, 200% font size, landscape, 840dp wide, with the keyboard open, and in both languages.
