# Plan: Phase 11b — Durable Reminders

## Task groups

### Group 1 — Safe files

- [x] `pa.storage.fs/replace-file!`: temporary file, sync, move; keeps links and permissions
- [x] Use it for scheduled and completed tasks, session metadata and `memory.md`
- [x] `load-tasks` skips what is not a task, with a warning naming the file
- [x] Tests: a reader never sees half a file; links and permissions survive; a core starts with an
      empty, a malformed and a wrong task file

### Group 2 — Reminders that survive

- [x] `pa.storage.notifications`: write, delete, load
- [x] `:notification/write` and `:notification/delete` effects, returned by `:reminder/due`,
      `:notification/dismiss` and `:notifications/clear`
- [x] `:notifications/loaded` at startup, before overdue tasks fire
- [x] Adding a notification with a pending id replaces it
- [x] `:task/completed` moves the task's file, through a `:task/complete` effect
- [x] The notification carries when it was due, and the TUI shows it
- [x] Tests for each decision, and for the order of saving and completing

### Group 3 — The real thing

- [x] Kill a real core after a reminder fired; see it again after a restart; dismiss it; see that
      it stays away
- [x] Update the roadmap, `CLAUDE.md` if a rule changed, and this checklist

## Notes

- Group 2 uses Group 1's function. One pull request.
- A core older than this phase ignores `notifications/`, so going back is safe.
