# Plan: Phase 11c — OS Notifications

## Task groups

### Group 1 — The app

- [x] `notifier-macos/`: Swift source, `Info.plist`, icon, and a build script without an Xcode project
- [x] Post, remove, and report buttons, clicks, permission and errors
- [x] End with stdin; `--ask-permission` for the installer
- [x] Build it in CI on macOS

### Group 2 — The core shows reminders

- [x] `pa.notifier`: run the app, start it again with growing pauses, stop it with the core
- [x] Off in `system.edn`, on in `daemon.edn`; the scheduler depends on it
- [x] `:popup/show` from `:reminder/due`, `:popup/remove` when reminders are dismissed or cleared
- [x] Tests with a stand-in for the app

### Group 3 — Buttons and clicks

- [x] Dismiss
- [x] `:notification/snooze`: the same reminder, due later, saved before the old one is deleted
- [x] A click opens the assistant
- [x] Tests for each decision, and for a crash while snoozing

### Group 4 — Installing, and the real thing

- [x] `ada install-notifier`, also run by `ada install-agent`; works without Swift, with a message
- [x] A real run in a temporary `PA_HOME`, with the person clicking
- [x] Permission after a rebuild
- [x] The real agent under launchd
- [x] `README.md`, `CLAUDE.md`, `tech-stack.md`, roadmap, and this checklist

## Notes

- One pull request. Each group builds on the one before.
- The last real run replaces the installed core, so it needs the person's approval first.
