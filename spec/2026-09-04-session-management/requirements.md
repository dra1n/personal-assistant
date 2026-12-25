# Requirements: Phase 10 — Session Management

## Goal

Make a *session* a first-class, named, persistent object rather than an implicit
consequence of how long a process happened to run. Today `<PA_HOME>/events/events.edn`
is one append-only log that has been growing since Phase 2 (~5MB), holding every
conversation the assistant has ever had, undifferentiated. This phase replaces it with
one directory per session — `events.edn` plus a `session.edn` metadata sidecar —
created lazily on the first user message, named from its own content when it ends, and
selectable at runtime through `/save`, `/load`, `/sessions`, and `/new`. It lands
before the core/UI split deliberately: the split leaves extraction with no trigger, and
a real session boundary is a better answer than the debounce window Phase 11 would
otherwise have to approximate one with.

## Scope

### In scope

**Storage layout & the `:storage/events` seam**
- On-disk layout: `<PA_HOME>/events/<session-dir>/{events.edn,session.edn}`.
- Provisional sessions named `.live-<start-timestamp>`; saved sessions named
  `<start-timestamp>-<content-slug>`. The directory name is the discriminator.
- `session.edn` sidecar: `{:session/id :session/title :session/slug :session/created-at
  :session/ended-at :session/message-count :session/tags :session/summary}`.
- Rework `:storage/events` to hold the active path in an atom —
  `{:path-fn :append-event! :switch! :current}` — rather than closing over one path at
  `ig/init-key`. The dispatcher ctx keeps its current shape.
- Lazy creation: the first `:user/message` with no active session creates the
  provisional directory and its initial `session.edn`. Connecting creates nothing.
- Scheduler-originated events are not session events and are never written to a session
  log.
- Crash recovery on startup: scan for `.live-*` directories, promote each in turn
  (oldest first) through the same closing path a clean quit uses — extract, name, save —
  and do not resume any of them as the active session.
- Recency guard on recovery: skip a `.live-*` whose `events.edn` was modified within the
  last few minutes, so one process does not rename a directory another is appending to.

**Naming**
- LLM-generated name: short kebab-case slug plus one-line title, prefixed with the
  session's start timestamp for sortability
  (`2026-09-04T14-32-sqlite-wal-and-write-locks`).
- Deterministic fallback when the LLM is unavailable or the conversation is too short:
  timestamp plus the first few words of the opening user message.
- Slug sanitation (length cap, filesystem-safe characters, no leading dot) and collision
  handling on rename.

**Commands**
- `/save [name]` — rename the provisional session now; the session stays active and
  keeps appending. Given a name, it also renames a session that is already saved.
- `/load` — Phase 7 selector overlay over saved sessions via a new
  `pa.ui.selector.sources/session-source`.
- `/load <name>` — non-interactive form.
- `/sessions` — list saved sessions with title, date, and message count from the
  sidecars.
- `/new` — end the current session and start a fresh one without leaving the client.

**Session lifecycle & extraction**
- Save on quit: the existing `:app/quit-requested` → `:extraction/run` path finalizes
  the session.
- Double-run guard: `/save` followed by quit must not extract twice, and an
  already-named session is not renamed again unless the person asks by name.
- Extraction becomes session-scoped: it reads the active session's events, not
  `:events/recent` or a global log.
- Session provenance on extracted memories: `:memory/session-id` written through
  `pa.memory.records` and the extraction path into the SQLite index (`pa.db.schema`,
  `pa.db.memory`).

**Runtime state**
- `:session/current` in `pa.state.db/initial-db` — id, title, path, provisional? — with
  transitions in `pa.state.transitions` and a query in `pa.state.queries`.
- Active session shown in the TUI header (`pa.ui.view.layout`) beside the model name; an
  unsaved session looks unsaved.

**Roadmap correction**
- Correct the Phase 11 premise that "the scheduler can advance the conversation with
  nobody connected" — nothing scheduled writes to `:conversation` today — and replace
  its debounce-window placeholder for extraction with session-scoped extraction.

### Out of scope

- Concurrent sessions. Exactly one is active; what `/load` means with two clients
  attached is Phase 11's problem, because that is where multiple clients first exist.
- Branching or forking a session.
- Cross-session search beyond what directory names and `session.edn` give for free.
  Semantic search over sessions is a Phase 12 memory concern.
- Migration of memory records already extracted under the single-log regime.
- Any migration, import, or compatibility handling for the old
  `<PA_HOME>/events/events.edn`. It is deleted by hand, once, outside the app.
- Persisting a fired-but-undismissed `:reminder/due` notification across restart. It
  stays in memory and dies with the process; if it should ever survive, it belongs next
  to tasks as durable global state, not inside a session.
- The single-instance process lock. That is Phase 11; this phase uses the mtime recency
  guard as an interim.

## Design decisions

1. **Naming is split out of extraction.** The roadmap proposes folding naming into the
   extraction pass as "one more field in that response, not a separate round trip." That
   collides with `/save` being a checkpoint: a mid-session `/save` would run extraction
   and write memories from a conversation that is not over, and the double-run guard
   would then have to track *which turns* were already extracted rather than merely
   whether extraction ran. Instead, naming is its own small LLM call (slug + title).
   `/save` names and renames only, writing no memories. Extraction stays on true session
   end — quit, `/load`, `/new` — and is session-scoped. The cost is one extra small call
   per session; the gain is that `/save` is genuinely a checkpoint and the guard stays a
   simple `provisional?` / `extracted?` pair. **This supersedes the roadmap's "Fold
   naming into the extraction pass" item.**

2. **Naming failure degrades the name, never the durability.** A session must always end
   up saved. The deterministic fallback is not an error path to be surfaced as a
   failure; it is the normal outcome when the LLM is unavailable or the conversation is
   too short to name.

3. **The directory name is the only state discriminator.** `.live-<ts>` vs
   `<ts>-<slug>`. Recovery is a listing, not a bookkeeping problem — no lockfile, no
   status field in `session.edn` that could disagree with the directory. The leading dot
   also keeps unsaved work out of ordinary listings and globs.

4. **No existence check for the legacy log, anywhere.** Nothing may probe for
   `<PA_HOME>/events/events.edn`, skip it, warn about it, or clean it up. A one-line
   compatibility check is exactly the kind of thing that outlives the file by years, and
   there is nothing to preserve: its memories were already extracted into
   `<PA_HOME>/memory/` and the SQLite index, and nothing reads it back except a
   whole-file replay.

5. **Scheduler events are excluded by construction, not filtered on read.** A session log
   exists to be replayed into `:conversation`, and no scheduler event contributes to it:
   `:reminder/due` adds a notification, `:task/{schedule,advanced,completed}` and
   `:tasks/loaded` move `:tasks/scheduled`, and
   `:scheduler/{periodic-reflection,consolidate-wisdom}` fire effects that write memory
   files. Replaying them would also duplicate a source of truth that already exists —
   task state is durable in `<PA_HOME>/tasks/` (`pa.scheduler.tasks/write-task!`,
   `delete-task!`) and restored by `:tasks/loaded` at init, so a session log replaying
   them could disagree with the directory.

6. **A promoted session is closed, not resumed.** Automatically reopening a crashed
   session means a crash loop reopens the same directory every boot. Recovery saves and
   closes; the client starts fresh or picks it with `/load`.

7. **`/load` saves the outgoing session first.** Switching away must never strand events
   in a provisional directory.

8. **Loading resumes, it does not copy.** New events extend the loaded session's own
   `events.edn` via `:switch!`.

9. **Reuse the Phase 7 selector, do not fork it.** `/load`'s picker is a new
   `pa.ui.selector.sources/session-source` driven by `pa.ui.selector.state`, exactly as
   MCP resources were added in Phase 9.

10. **Listing never parses `events.edn`.** The sidecar exists so `/sessions` and
    `/load`'s picker read N small files, not N multi-megabyte ones.

11. **Storage stays human-readable** (mission: *Inspectable state*). `session.edn` is
    EDN, `events.edn` stays newline-delimited EDN, and `java.time.Instant` round-trips
    through the existing `print-method` in `pa.storage.events`.

## Context

- **The seam is already in the right place.** `pa.storage.events` computes one path at
  `ig/init-key` and hands `:append-event!` into the dispatcher ctx
  (`pa.runtime.dispatcher`); `pa.runtime.replay/replay` and `replay-from-disk` already
  take a path. Sessions make that path mutable at runtime rather than fixed at init —
  every existing caller goes through `:append-event!` already, so callers do not change.
- **Replay is already session-shaped.** `pa.runtime.replay/replay` applies only the `:db`
  effect and skips every external effect, on a local atom that never touches `db/db`.
  Replaying a loaded session into `:conversation` needs no new machinery.
- **Extraction already runs at exactly the right moment.** `pa.memory.extraction` reads
  the whole conversation when a session ends and already produces a title and summary
  for its ephemeral/journal record. What changes is *which* conversation it reads: the
  active session's events, not the process's.
- **`pa.memory.records` has no source field today**, so a memory cannot be traced back
  to the conversation it came from. `:memory/session-id` is what makes "why does it
  believe this?" answerable — a direct expression of the mission's *Observable* and
  *Replayable* values.
- **Phase 11 inherits an answer instead of a placeholder.** Its entry currently proposes
  a debounce window as a proxy for a session boundary, and asserts the scheduler can
  advance the conversation with nobody connected. Both are corrected here.
