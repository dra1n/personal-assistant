# Validation: Phase 10 — Session Management

## Definition of done

A session is a named directory on disk with its own event log and metadata sidecar,
created on the first user message and named from its own content when it ends.
`/save`, `/load`, `/sessions`, and `/new` work from the TUI; a crashed session is
promoted on the next start rather than lost; extraction reads the session that actually
ended and stamps every memory it writes with the session it came from. The legacy
single `events.edn` is referenced nowhere in the codebase. Phase 11's roadmap entry has
been corrected to inherit these answers rather than approximate them. Merged means: the
full test checklist below is green, a real dogfood run behaved correctly on disk, and
the roadmap agrees with the shipped code.

## Checklist

### Tests

- [x] Layout round-trip: append into a provisional session, save it, and `load-events`
      from the renamed directory returns the same events.
- [x] Lazy creation: connecting and dispatching non-user events creates no directory; the
      first `:user/message` creates exactly one.
- [x] `session.edn` round-trip, including `Instant` fields surviving as they do in
      `events.edn`.
- [x] Naming — happy path: a fixture conversation produces a sanitized,
      timestamp-prefixed slug.
- [x] Naming — degradation: an LLM failure falls back deterministically and the session
      is still saved.
- [x] Naming — collision: same slug, same minute resolves without overwriting either
      directory.
- [x] Naming shapes are unambiguous: a provisional directory never matches the saved
      pattern and a saved one never matches the provisional pattern.
- [x] `/load` replays the target session into `:conversation` and subsequent events append
      to that session's log, not the previous one.
- [x] `/load` saves the outgoing session first — no events stranded in a provisional
      directory by switching away.
- [x] Extraction is session-scoped: two sessions in one process extract separately and
      neither sees the other's events.
- [x] Memory provenance: an extracted memory carries `:memory/session-id` and the SQLite
      row round-trips it.
- [x] Scheduler events touch no session log: with a session active, firing a reminder and
      advancing a task leave its `events.edn` byte-identical; with no session active, both
      still work and create no directory.
- [x] Crash recovery: a `.live-*` directory left behind is promoted to a named session on
      startup, using the same naming path a clean quit uses.
- [x] Crash recovery: two `.live-*` directories are promoted oldest-first.
- [x] Crash recovery: a promoted session is not resumed as the active one.
- [x] Recovery skips a `.live-*` whose `events.edn` was modified moments ago, so a second
      process does not rename a session another is still writing.
- [x] Quit path: quitting saves and names the session exactly once, and a `/save`
      immediately before quit does not produce a second extraction.
- [x] The pre-existing suite still passes in full — no regressions in storage, replay,
      extraction, scheduler, commands, or UI namespaces.

### Behaviors

- [x] `/save` with no argument renames the provisional directory to a content-derived
      name and the session keeps appending afterwards.
- [x] `/save <name>` uses the given name, overriding generation.
- [x] `/save` writes no memories — it is a checkpoint, not a session end.
- [x] `/load` with no argument opens the Phase 7 selector overlay over saved sessions,
      driven by `pa.ui.selector.sources/session-source` (the overlay is not forked).
- [x] `/load <name>` works non-interactively, matching the other commands' argument form.
- [x] `/sessions` lists title, date, and message count for saved sessions.
- [x] `/new` ends the current session and leaves the client on a blank conversation.
- [x] The TUI header shows the active session beside the model name, and an unsaved
      session visibly reads as unsaved.
- [x] A session with no user messages leaves no directory behind at all.

### Integration

- [x] **Dogfood run.** With the old `<PA_HOME>/events/events.edn` deleted by hand: start
      the real app, hold a multi-turn conversation, `/save`, continue the conversation,
      `/load` a different session, `/new`, and quit. Then inspect `<PA_HOME>/events/` and
      confirm — every directory is correctly named and shaped, no `.live-*` remains, each
      `session.edn` matches its log's message count, and the replayed `:conversation`
      after `/load` matched what the earlier session actually said.
- [x] **Grep proof of no legacy path.** A search across `src/`, `test/`, `resources/`,
      and `dev/` finds no reference to a single top-level `events/events.edn` — no
      existence check, no fallback, no warning, no cleanup. The session code path knows
      only about session directories.
- [x] **Phase 11 handoff.** `spec/roadmap.md` Phase 11 no longer proposes a debounce
      window as a proxy for a session boundary, and no longer claims the scheduler can
      advance the conversation with nobody connected.
- [x] **Roadmap agrees with the code.** Phase 10's "fold naming into the extraction pass"
      item is marked superseded, with a pointer to the split-naming decision in
      `requirements.md`.
- [x] `:storage/events` still hands `:append-event!` into the dispatcher ctx unchanged —
      no caller outside the session code had to learn about paths.
- [x] Replay through `pa.runtime.replay` still applies only `:db` and leaves the live
      `db/db` atom untouched when loading a session.
- [x] The SQLite schema change for `:memory/session-id` applies cleanly to an existing
      index without losing rows.

## Merge criteria

All of the following must be true:

1. Every box in **Tests**, **Behaviors**, and **Integration** above is checked.
2. The full suite passes via `test/runner.clj` auto-discovery, with no test namespace
   registered by hand.
3. The dogfood run was performed against a real `<PA_HOME>` and its on-disk result was
   inspected, not assumed.
4. No code anywhere probes for, skips, warns about, or cleans up the legacy
   `events.edn` — verified by grep, per requirements §Design decisions 4.
5. Phase 10's items in `spec/roadmap.md` are checked off, its superseded naming item is
   annotated, and Phase 11's entry is corrected.
6. A session can always be saved: no code path exists where naming failure loses a
   conversation.
