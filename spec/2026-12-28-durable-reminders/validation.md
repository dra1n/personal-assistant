# Validation: Phase 11b — Durable Reminders

## Definition of done

A reminder that has fired is shown until someone dismisses it, even if the core was killed in the
meantime. No single damaged task file keeps the core from starting, and a crash while a file is
being rewritten leaves the old content or the new, never neither.

## Checklist

### Tests

- [x] A reader running against a writer never finds a replaced file empty or partial
- [x] Replacing a file keeps its permissions, and a symbolic link to it
- [x] Unreadable task files are skipped, and the others are loaded
- [x] A fired reminder is loaded by the next start; a dismissed or cleared one is not
- [x] The notification is on disk before the task is completed
- [x] A reminder that fires twice shows once
- [x] Notices that are not reminders are never written
- [x] Dismissing an id that is not pending touches no file

### Behaviors

- [x] A real core starts with an empty file in `tasks/scheduled/`, and logs which one it skipped
- [x] A real core, killed with `kill -9` after a reminder fired, shows the reminder after a restart
- [x] The same reminder, dismissed, does not return after another restart
- [x] The TUI shows when a reminder was due

### Integration

- [x] Heartbeat jobs, `/save`, `/load` and saving facts to `memory.md` work as before
- [ ] CI is green on Linux and macOS

## Merge criteria

1. Everything above is ticked.
2. The three real-core behaviors were observed with a temporary `PA_HOME`, not only tested.
