# Requirements: Phase 11b — Durable Reminders

## Goal

No crash, restart or half-written file may lose a reminder, or keep the core from starting. Since
Phase 11 the core runs unattended and launchd restarts it. A reminder that fires at 3am has to be
there for the client that connects at 9am, whatever happened to the process in between.

## Scope

### In scope

- One function that replaces a file in one step, used for scheduled and completed tasks, session
  metadata, `memory.md` and saved notifications.
- Starting despite a task file that cannot be read.
- Fired reminders saved until dismissed, and loaded at startup.
- Showing when a reminder was due.

### Out of scope

- Other notifications ("Saved as…", command errors). They answer something just done, and mean
  nothing after a restart.
- Files that are only appended to: session logs, input history, daily memories.
- Expiry, snoozing, and OS notifications.
- `cognition/reflections/`, which Phase 12 removes.

## Design decisions

1. **A saved reminder never expires.** It stays until dismissed. Nothing disappears silently, and
   `Ctrl-X` clears them all.
2. **One EDN file per reminder, `<PA_HOME>/notifications/<id>.edn`**, beside `tasks/` and like it
   (mission.md: all storage is human-readable). Dismissing deletes the file.
3. **Handlers decide what is saved.** `:reminder/due` returns a write effect, and dismissing or
   clearing a delete effect for the reminders among what was pending. A client's id is never used
   to build a path unless it is one of those.
4. **The task is completed after the notification is saved, not before.** Moving the task's file
   becomes an effect of `:task/completed`, which the dispatcher handles after `:reminder/due`. A
   crash in between fires the reminder again rather than losing it.
5. **A notification's id is its identity.** Adding one that is already pending replaces it, so a
   reminder fired again shows once.
6. **Files are replaced by writing a temporary file next to them and moving it over.** The file is
   not synced to the disk first: that took up to a second on a busy one, and would hold up the
   dispatcher. It leaves a power cut, as opposed to a crash, as a remaining risk.
   A symbolic link stays a link, and the file keeps its permissions: `memory.md` belongs to the
   person, who may keep it elsewhere or have made it private.
7. **An unreadable file is skipped with a warning and left where it is**, so it can be looked at.
   A heartbeat job whose file is unreadable is registered again from `heartbeat.md`.
8. **A reminder shows when it was due**, always, not only when it is late.

## Context

- Found on 2026-12-28: an empty file in `tasks/scheduled/` ends startup with a
  `NullPointerException`. Under launchd the core would restart and fail without end.
- Phase 11 fixed the same kind of write for session metadata, after CI caught a reader finding the
  file empty.
- The phase was drawn up from the backlog entry "Persist pending notifications across a restart".
