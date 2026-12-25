# Plan: Phase 10 — Session Management

Groups mirror the roadmap's subsections so progress here is directly checkable against
`spec/roadmap.md`. Task items map ~1:1 to roadmap items; the one deliberate divergence
is marked **(deviates)** and is justified in `requirements.md` §Design decisions 1.

## Task groups

### Group 1 — Storage layout & the `:storage/events` seam
- [x] Define the on-disk layout: `<PA_HOME>/events/<session-dir>/events.edn` plus
      `<PA_HOME>/events/<session-dir>/session.edn`, with provisional sessions under the
      same parent behind a reserved `.live-` prefix.
- [x] Make the directory name the discriminator: provisional is `.live-<start-timestamp>`,
      saved is `<start-timestamp>-<content-slug>`. The two shapes must not be confusable
      by anything scanning the events directory.
- [x] Define and write the `session.edn` sidecar: `{:session/id :session/title
      :session/slug :session/created-at :session/ended-at :session/message-count
      :session/tags :session/summary}`.
- [x] Rework `:storage/events` so the active path lives in an atom rather than being
      closed over at `ig/init-key`: `{:path-fn :append-event! :switch! :current}`.
      Confirm the dispatcher ctx shape is unchanged.
- [x] Lazy creation: the first `:user/message` with no active session creates the
      provisional directory and the initial `session.edn`. Connecting, or dispatching a
      system/scheduler event, creates nothing.
- [x] Exclude scheduler-originated events from session logs by construction — not by
      filtering on read.
- [x] Verify by hand that nothing in the codebase references the legacy
      `<PA_HOME>/events/events.edn`: no existence check, no skip, no warning, no cleanup.

### Group 2 — Naming
- [x] Add a session-naming LLM call producing a short kebab-case slug plus a one-line
      title, prefixed with the session's start timestamp for sortability.
      **(deviates)** — a small dedicated call, not a field folded into extraction.
- [x] Slug sanitation: length cap, filesystem-safe characters, no leading dot (which
      would collide with the provisional prefix).
- [x] Deterministic fallback when the LLM is unavailable or the conversation is too short
      to name: timestamp plus the first few words of the opening user message.
- [x] Collision handling on rename — same slug, same minute — without overwriting.
- [x] Make naming idempotent: a session whose name is no longer provisional is not
      renamed again.

### Group 3 — Crash recovery
- [x] Startup scan of `<PA_HOME>/events/` for `.live-*` directories.
- [x] Promote each through the same naming-and-rename path a clean quit uses — recovery
      is the save path, not a second implementation of it.
- [x] Promote several in turn, oldest first; never assume at most one.
- [x] Do not resume a promoted session as active — it is saved and closed; the client
      starts fresh or picks it with `/load`.
- [x] Interim multi-process guard: skip a `.live-*` whose `events.edn` was modified within
      the last few minutes. Note in code that Phase 11's single-instance lock supersedes
      this.

### Group 4 — Commands
- [x] `/save [name]` — rename the provisional session now, with an optional explicit name
      overriding generation. The session stays active and keeps appending. No extraction.
      An explicit name also renames a session that is already saved; nothing automatic does.
- [x] `pa.ui.selector.sources/session-source` — a new source over saved sessions, driven
      by `pa.ui.selector.state`. Do not fork the overlay.
- [x] `/load` — open the selector overlay over that source.
- [x] `/load <name>` — non-interactive form, matching the other commands' argument
      behaviour.
- [x] Load mechanics: save the outgoing session first, run extraction on it, replay the
      target's `events.edn` through `pa.runtime.replay/replay` into `:conversation`, and
      `:switch!` `:storage/events` to append there.
- [x] Terminate a truncated last line before appending to a loaded log. `load-events`
      skips the half-written event a crash leaves, but the next append would land on the
      same line and be lost with it.
- [x] `/sessions` — list saved sessions with title, date, and message count, read straight
      from the `session.edn` sidecars.
- [x] `/new` — end the current session (extract + name) and start a fresh one without
      leaving the client.

### Group 5 — Session lifecycle & extraction
- [x] Save on quit: `:app/quit-requested` → `:extraction/run` (`:quit? true`) finalizes —
      extraction runs, then the rename happens on its completion.
- [x] Double-run guard: `/save` followed by quit must not extract twice, and an
      already-named session is renamed only if its name was provisional. Track
      `extracted?` and `provisional?` separately.
      `extracted?` is `:session/extracted-turns` in the sidecar, a count rather than a
      flag, so a resumed session extracts only the turns added since.
- [x] Make extraction session-scoped: it reads the active session's events, not
      `:events/recent` or a global log.
- [x] Add `:memory/session-id` to `pa.memory.records`.
- [x] Write session provenance through the extraction path into the SQLite index
      (`pa.db.schema` column + migration, `pa.db.memory` read/write).

### Group 6 — Runtime state & UI
- [x] Add `:session/current` to `pa.state.db/initial-db` — id, title, path, provisional?.
- [x] Transitions in `pa.state.transitions` for session created / renamed / switched.
- [x] Query in `pa.state.queries`.
- [x] Show the active session in the TUI header (`pa.ui.view.layout`) beside the model
      name; an unsaved session must look unsaved.

### Group 7 — Tests
- [ ] Layout round-trip: append into a provisional session, save it, `load-events` from
      the renamed directory returns the same events.
- [ ] Lazy creation: connecting and dispatching non-user events creates no directory; the
      first `:user/message` creates exactly one.
- [ ] `session.edn` round-trip, including `Instant` fields surviving as they do in
      `events.edn`.
- [ ] Naming: a fixture conversation produces a sanitized, timestamp-prefixed slug; an
      LLM failure falls back deterministically and still saves; a slug collision resolves
      without overwriting.
- [x] `/load` replays the target session into `:conversation` and subsequent events append
      to that session's log, not the previous one.
- [x] `/load` saves the outgoing session first — no events stranded in a provisional
      directory by switching away.
- [x] Extraction is session-scoped: two sessions in one process extract separately and
      neither sees the other's events.
- [x] Memory provenance: an extracted memory carries `:memory/session-id` and the SQLite
      row round-trips it.
- [ ] Scheduler events touch no session log: with a session active, firing a reminder and
      advancing a task leave its `events.edn` byte-identical; with no session active, both
      still work and create no directory.
- [x] Crash recovery: a `.live-*` directory is promoted on startup via the clean-quit
      naming path; two are promoted oldest-first; a promoted session is not resumed as
      active.
- [x] Recovery skips a `.live-*` whose `events.edn` was modified moments ago.
- [ ] Naming shapes are unambiguous: a provisional directory never matches the saved
      pattern and a saved one never matches the provisional pattern.
- [x] Quit path: quitting saves and names the session exactly once, and a `/save`
      immediately before quit does not produce a second extraction.

### Group 8 — Roadmap handoff to Phase 11
- [ ] Correct the Phase 11 premise that "the scheduler can advance the conversation with
      nobody connected" — nothing scheduled writes to `:conversation` today. Note that a
      proactive assistant turn is the change that would reopen the decision.
- [ ] Replace Phase 11's debounce-window placeholder for extraction with session-scoped
      extraction, resolved here.
- [ ] Mark Phase 10's naming item in `spec/roadmap.md` as superseded by the split-naming
      decision, so the roadmap and the shipped code agree.

## Notes

**Sequencing.** Groups 1 → 2 → 3 are strictly ordered: the layout defines the two
directory shapes, naming turns one into the other, and recovery is naming applied to
orphans. Group 4 depends on 1 (the `:switch!` seam) and 2 (`/save` needs a name). Group 5
depends on 4 for the `/load` and `/new` boundaries but is otherwise independent of 3.
Group 6 can be built any time after 1 and is the cheapest way to see the rest working.
Group 8 is documentation and lands last.

**Test placement.** Group 7 lists the roadmap's test items as one block for checkability
against the roadmap, but write each test alongside the group it covers rather than
saving them all for the end. `test/runner.clj` auto-discovers `*_test.clj` — do not
register namespaces by hand.

**The one high-risk item** is Group 5's double-run guard, because it is the only place
where two paths (`/save`, quit) can both fire against one session. Get its tests written
before its implementation.

**Interim, not permanent.** The mtime recency guard in Group 3 is a stand-in for Phase
11's single-instance lock. Say so in the code, at the guard.
