# Roadmap

Phases are ordered by dependency — each builds on the last. Phases 0–12 are all broken into concrete micro-steps. Unprioritized future ideas that aren't part of this sequence live in [ideas-backlog.md](ideas-backlog.md) — add to it freely without renumbering anything here.

Status legend: `[ ]` not started · `[~]` in progress · `[x]` done

---

## Phase 0 — Foundation & Boilerplate

Goal: Establish development ergonomics and architectural skeleton. No AI functionality.

- [x] Create `deps.edn` with initial dependencies (Integrant, Timbre, core.async, Portal)
- [x] Define namespace layout (`pa.core`, `pa.system`, `pa.runtime`, etc.)
- [x] Wire Integrant system map with placeholder components
- [x] Add Timbre logging with basic console appender
- [x] Set up Portal integration and `tap>` plumbing in dev namespace
- [x] Add `dev/user.clj` with REPL helpers (`start`, `stop`, `reset`)
- [x] Add charm.clj dependency; render a static "hello" terminal frame
- [x] Create a minimal event bus (core.async channel + dispatcher stub)
- [x] Confirm system starts, stops cleanly, and REPL workflow is ergonomic
- [x] Write smoke tests: system starts, all Integrant components initialize and halt without error

---

## Phase 1 — Runtime & State Model

Goal: Build the foundational event-driven cognitive runtime.

This phase establishes:
- runtime orchestration
- deterministic event processing
- effect execution
- coeffect injection
- observability foundations
- replay/debugging capabilities

This is runtime engineering, not AI engineering. No sophisticated cognition yet.

Avoid:
- autonomous loops
- complex memory retrieval
- embeddings
- agent frameworks
- direct tool execution from handlers

**Core architectural model**

The runtime follows a re-frame-inspired architecture:

```text
event
  -> coeffect injection
  -> event handler
  -> declarative effects
  -> runtime effect execution
```

Handlers should:
- receive contextual inputs through coeffects
- return declarative effects
- avoid direct side effects
- remain mostly deterministic and testable

The runtime executes effects explicitly.

Conceptual runtime loop:

```text
dispatch event
   ↓
inject coeffects
   ↓
run event handler
   ↓
obtain effects map
   ↓
execute effects
   ↓
effects may dispatch more events
```

**Event model**

Events represent immutable facts — things that already happened. Events should be immutable, serializable, persistable, and traceable.

Examples:

```clojure
{:event/type :user/message
 :text "hello"}
```

```clojure
{:event/type :scheduler/tick}
```

```clojure
{:event/type :memory/stored}
```

- [x] Define event schema (EDN map with `:event/type`, `:id`, `:timestamp`; payload as top-level keys)
- [x] Implement event dispatcher — routes events to registered handlers by `:event/type`
- [x] Wire dispatcher as an Integrant component

**Coeffects**

Handlers should not directly fetch runtime dependencies. Runtime context is injected through coeffects.

```clojure
{:db ...
 :now ...
 :config ...
 :runtime ...
 :event ...
}
```

Future coeffects may include: retrieved memories, active tasks, identity/personality context, scheduler state.

Handlers become context-aware reducers rather than imperative services.

- [x] Define coeffect map schema (`{:db :now :config :runtime :event}`)
- [x] Implement coeffect injector for each key: `:db` (current state), `:now` (wall clock), `:config`, `:runtime`, `:event` (the triggering event)
- [x] Wire coeffect injection into the dispatch pipeline: enrich context before handler runs
- [x] Handlers receive coeffect map and return effects map — no direct side effects inside handlers

**Effect system**

Handlers return declarative effects maps. Effects represent intended operations, not immediate execution. The runtime owns effect execution.

Example:

```clojure
{:state
 (update db :conversation conj
         {:role :user
          :text (:text event)})

 :dispatch
 {:event/type :conversation/updated}

 :log/info
 {:message "User message received"}}
```

Effect vocabulary for this phase:

Runtime effects:
```clojure
:state
:dispatch
:dispatch-later
```

Observability effects:
```clojure
:log/info
:trace
:tap
```

Persistence effects (`:event/store`) are defined here but implemented in Phase 2. Additional effect types (HTTP, tools, memory persistence, scheduling, embeddings, notifications) are added in later phases.

- [x] Define effect descriptor schema (map keyed by effect type, values are params)
- [x] Implement `:db` effect — resets the in-memory state atom to the new value
- [x] Implement `:dispatch` effect — enqueues a new event onto the event bus
- [x] Implement `:dispatch-later` effect — schedules a delayed event dispatch
- [x] Implement `:log/info` effect — writes structured log entry via Timbre
- [x] Implement `:trace` effect — records a trace entry in the runtime trace log
- [x] Implement `:tap` effect — emits a value via `tap>` for Portal inspection
- [x] Implement effect executor: receives effects map returned by handler, dispatches each effect type
- [x] Wire effect executor into the dispatcher (stateless — no separate Integrant component needed)

The runtime should maintain an effect execution registry:

```clojure
(defmulti execute-effect ...)
```

Effect execution should remain observable, traceable, replaceable, and testable.

Distinguish between:
- Pure/internal effects: `:state`, `:dispatch`
- External/non-deterministic effects: HTTP requests, filesystem access, API calls

This distinction matters for replay, testing, and deterministic debugging.

**Runtime state**

Runtime state should only change through effects. Avoid direct atom mutation, hidden `swap!`, and arbitrary side effects inside handlers. The `:state` effect is the canonical state transition mechanism.

This improves replayability, observability, debugging, and auditability.

Initial runtime state should remain intentionally small — this is runtime operational state, not long-term assistant memory:

```clojure
{:conversation []
 :tasks {}
 :events/recent []
 :ui {}
}
```

- [x] Define initial runtime state shape (`{:conversation [], :tasks {}, :events/recent [], :ui {}}`)
- [x] State transitions only via `:db` effect — no direct `swap!` or `reset!` outside the executor

**Interceptor chain**

The runtime should support interceptor-style processing similar to re-frame.

Potential interceptor responsibilities: tracing, logging, metrics, validation, timing, safety checks, effect auditing.

```text
event
 -> tracing interceptor
 -> coeffect injection
 -> handler
 -> effect validation
 -> effect tracing
 -> effect execution
```

- [x] Design interceptor chain: tracing → coeffect injection → handler → effect validation → effect tracing → effect execution
- [x] Implement interceptor protocol and chain runner; all dispatch flows through the chain
- [x] Support per-handler interceptors: reg-handler accepts an optional interceptor vector for event-type-specific coeffect injection

**Replayability foundations**

The architecture should support reconstructing runtime behavior from initial state + event history. This enables deterministic debugging, event replay, cognition inspection, and runtime tracing. Replayability is a core architectural goal.

- [x] Accumulate dispatched events in `:events/recent` runtime state
- [x] Write replay function: reconstruct state from initial state + in-memory event sequence (no persistence yet — that is Phase 2)
- [x] Expose runtime state via `tap>` after every `:db` transition (via `db-tap-interceptor`)

**UI boundary**

The UI must remain a thin runtime client. The UI dispatches events and subscribes to runtime state. The UI must not directly mutate state, execute tools, or call cognition logic. This separation is a core architectural constraint.

- [x] Enforce UI boundary: pa.ui.* dispatches events and reads runtime state only via pa.runtime.queries — no direct state mutation, no cognition calls
- [x] Subscribe mechanism: tap> → core.async channel → recurring charm command delivers :runtime/db-updated into the loop
- [x] Query layer: pa.runtime.queries provides pure selector fns; all consumers use these instead of reaching into db structure directly

**Tests**

- [x] Write unit tests for dispatch → coeffect injection → handler → state transition
- [x] Write replay test: fixture event sequence → replay → assert reconstructed state matches expected

**Deliverables**

By the end of Phase 1, the system should support: runtime state model, event dispatching, coeffect injection, effect execution, declarative state transitions, structured tracing, replay/debugging foundations, observable runtime behavior, and thin UI integration. No advanced AI behavior required yet.

---

## Phase 2 — Persistent Storage & Memory Foundation

> **Namespace refactor note (from Phase 1):**
> As persistence concerns become clearer, consider splitting runtime orchestration from persistence/model concerns.
>
> Potential direction:
>
> ```text
> pa.runtime.*  -> orchestration/event/effect pipeline
> pa.storage.*  -> filesystem persistence
> pa.db.*       -> SQLite indexing/query layer
> pa.memory.*   -> semantic memory domain
> ```
>
> The dependency direction should remain one-way:
>
> ```text
> runtime -> storage/db/memory
> ```
>
> Avoid allowing persistence layers to depend on runtime orchestration.

---

### Goal

Establish a durable, inspectable, recoverable storage architecture.

This phase defines:

* canonical memory ownership
* operational persistence
* replay foundations
* indexing/query infrastructure
* startup/bootstrap semantics
* synchronization boundaries

The system should clearly distinguish between:

* semantic memory
* operational runtime persistence
* query/index infrastructure

---

### Storage Architecture

The project uses three distinct persistence layers.

---

#### 1. Semantic Layer (Canonical Cognition)

Purpose:

* human-readable assistant cognition
* inspectable/editable long-term memory

Storage:

* Markdown
* EDN where appropriate

Examples:

* memories
* reflections
* identity
* plans
* summaries

This layer is:

* canonical
* durable
* human-oriented

---

#### 2. Operational Runtime Layer

Purpose:

* runtime history
* replay/debugging
* event sourcing
* crash recovery

Storage:

* append-only EDN event log

Examples:

* dispatched events
* state transitions
* scheduler activity
* runtime traces

This layer is:

* append-only
* replayable
* operational

---

#### 3. Query/Index Layer

Purpose:

* fast retrieval
* filtering
* search
* indexing
* operational querying

Storage:

* SQLite

Examples:

* memory indexes
* tags
* summaries
* retrieval metadata
* task operational state

SQLite is:

* rebuildable
* disposable infrastructure
* NOT canonical cognition storage

---

### Canonical Ownership Rules

| Data Type             | Canonical Source          |
| --------------------- | ------------------------- |
| identity              | Markdown                  |
| semantic memory       | Markdown                  |
| runtime events        | append-only EDN log       |
| runtime state         | reconstructed from replay |
| retrieval metadata    | SQLite                    |
| indexes/search tables | SQLite                    |

---

### Important Architectural Rule

Markdown owns semantic content.

SQLite owns:

* indexes
* retrieval metadata
* operational query acceleration

SQLite must always be rebuildable from canonical artifacts.

The system should tolerate:

* SQLite corruption/deletion
  without:
* semantic memory loss

---

### assistant-data/ Layout

Create:

```text
assistant-data/
  identity/
    identity.md
    user.md
    agents.md

  memory/
    memory.md       ; always-loaded wisdom file (see Phase 5)
    daily/
    semantic/
    episodic/
    summaries/

  cognition/
    reflections/
    plans/

  tasks/
    active/
    completed/

  events/
    events.edn

  system/
    heartbeat.md
    tools.md

  workspace/          ; default read+write sandbox for filesystem tools

  sqlite/
    assistant.db
```

---

### Startup & Bootstrap Semantics

The runtime must support clean initialization on a new machine.

---

### First Startup Responsibilities

If `assistant-data/` does not exist:

#### Create directory structure

Initialize all required folders.

---

#### Create identity templates

Generate default:

* `identity.md`
* `user.md`
* `agents.md`

using minimal starter templates.

---

#### Initialize SQLite schema

Create:

* `memories`
* `tasks`
* optional future index tables

---

#### Initialize event log

Create empty:

```text
assistant-data/events/events.edn
```

---

#### Start with empty semantic memory

No initial memories required.

---

### Recovery Semantics

The system must support rebuilding operational infrastructure from canonical artifacts.

Examples:

#### SQLite deleted/corrupted

System should support:

```clojure
(rebuild-memory-index!)
```

which:

* scans Markdown memory files
* rebuilds SQLite indexes

---

#### Runtime crash

Runtime state should reconstruct from:

* event replay
* persisted operational events

---

### Event Persistence

Persist important runtime events to:

```text
assistant-data/events/events.edn
```

The event log should remain:

* append-only
* serializable
* replayable

Events should reconstruct runtime state via replay.

SQLite should NOT be required for replay.

---

### Replay Pipeline

Replay flow:

```text
events.edn
   -> load events
   -> dispatch through runtime
   -> reconstruct state
```

Replayability is a core architectural goal.

---

### Identity Loading

Implement identity loaders for:

* `identity.md`
* `user.md`
* `agents.md`

The loader should:

* parse markdown
* produce normalized EDN maps
* inject identity context into runtime startup state

Identity files are canonical and human-editable.

---

### Memory Domain Model

Define explicit semantic memory record schema.

Initial shape:

```clojure
{:memory/id ...
 :memory/type ...
 :memory/path ...
 :memory/title ...
 :memory/summary ...
 :memory/tags ...
 :memory/created-at ...}
```

Important:

* markdown file stores canonical semantic content
* SQLite stores retrieval/index metadata

Avoid treating memory as:

* raw chat transcript blobs

---

### Memory Persistence Flow

Memory persistence should follow this lifecycle:

```text
memory record created
    ↓
Markdown writer persists canonical artifact
    ↓
:event/memory-stored emitted
    ↓
SQLite indexer updates retrieval metadata
```

Synchronization should be:

* event-driven
* asynchronous-friendly
* rebuildable

---

### Markdown Memory Writer

Implement:

* semantic memory serialization
* daily note writing
* append/update semantics

Example target:

```text
assistant-data/memory/daily/YYYY-MM-DD.md
```

Markdown artifacts should remain:

* readable
* manually editable
* portable

---

### Markdown Memory Reader

Implement:

* parsing daily memory files
* reconstructing memory records
* extracting metadata/tags

This enables:

* reindexing
* replay
* migration
* recovery

---

### SQLite Schema

Initial SQLite schema should remain intentionally small.

Suggested initial `memories` table:

```text
id
path
type
title
summary
tags
created_at
```

Avoid:

* giant schemas
* premature normalization
* storing full cognition payloads

---

### SQLite Synchronization

Implement index synchronization:

```text
Markdown memory
   -> metadata extraction
   -> SQLite index update
```

SQLite acts as:

* retrieval accelerator
  not:
* canonical semantic storage

---

### Initial Queries

Implement basic retrieval queries:

* recent memories
* filter by type
* filter by tags

Initially retrieval can remain simple.

Sophisticated semantic retrieval comes later.

---

### Integrant Components

Introduce dedicated persistence components.

Potential structure:

```clojure
:storage/fs
:storage/events
:db/sqlite
:memory/store
:memory/indexer
```

The runtime should depend on these services explicitly.

---

### Testing Goals

#### Replay Tests

Persist fixture events to disk log.

Replay runtime.

Assert reconstructed state matches expected state.

---

#### Memory Round-Trip Tests

```text
memory record
   -> markdown writer
   -> markdown reader
   -> reconstructed record
```

Assert semantic equivalence.

---

#### SQLite Integration Tests

```text
memory record
   -> sqlite index write
   -> query
   -> reconstructed metadata
```

Assert retrieval correctness.

---

#### Identity Loader Tests

Load fixture markdown identity files.

Assert normalized EDN structure matches expected output.

---

### REPL Verification Goals

At REPL, confirm:

* identity loads correctly
* replay reconstructs runtime state
* memory writes round-trip cleanly
* SQLite indexes rebuild correctly
* deleting SQLite and rebuilding succeeds

---

### Deliverables

By the end of Phase 2, the system should support:

* durable assistant-data layout
* append-only operational event persistence
* replayable runtime reconstruction
* canonical Markdown semantic memory
* SQLite retrieval/index infrastructure
* rebuildable indexes
* identity loading
* event-driven synchronization
* inspectable storage artifacts
* recovery/bootstrap workflows
* tested persistence round-trips

---

## Phase 3 — LLM Integration

Goal: Introduce controlled, abstracted LLM interaction.

- [x] Define LLM provider protocol (`invoke`, `stream`)
- [x] Implement OpenAI provider (HTTP via hato/http-kit, streaming SSE)
- [x] Implement Anthropic provider stub (same protocol, minimal implementation)
- [x] Build prompt assembly pipeline: identity + user context + memory snippets → messages list
- [x] Wire LLM invocation as an effect type (`{:effect/type :llm/invoke, ...}`)
- [x] Capture terminal text input: maintain a UI-local input buffer in `pa.ui.app`, accumulate key presses, and on Enter dispatch a `:user/message` event with the buffer contents, then clear the buffer (keeps the UI a thin client — input becomes an event, no direct state mutation)
- [x] Implement streaming response handler: emit partial tokens as events
- [x] Display streamed response in charm.clj terminal UI
- [x] Integrate conversation turn into event log (user message + assistant response as events)
- [x] Confirm LLM does NOT yet write memory or execute tools — only responds
- [x] Write tests for prompt assembly with fixture identity/memory data
- [x] Write tests for LLM provider protocol with a stub/mock provider
- [x] Write tests for streaming response handler: fixture SSE chunks → assert events emitted
- [x] Write test for terminal input capture: simulate key presses + Enter → assert a `:user/message` event is dispatched with the buffer contents and the buffer is cleared

---

## Phase 4 — Tool System (Filesystem)

Goal: Deterministic, observable, safe tool execution — establish the full tool
machinery, exercised end-to-end by the filesystem tools only. Network-backed
tools (web search, webpage retrieval) are deferred to Phase 4b and YouTube
transcripts to Phase 4c, so this phase can ship without HTTP concerns.

Infrastructure:

- [x] Define tool registry: a map of `tool-name → {:fn, :schema, :description}`
- [x] Implement tool invocation as an effect type (`{:effect/type :tool/invoke, :tool/name ..., :tool/args ...}`)
- [x] Add dry-run mode: log effect descriptor without executing
- [x] Add structured logging for every tool invocation (tool, args, result, duration)
- [x] Wire tool results back into the event bus as `:tool/result` events

Filesystem access policy:

The allowlist is **one list of roots, each carrying per-root capability flags**, so
read and write scopes can differ and sensitive paths can be explicitly excluded.
It lives in `assistant-data/system/tools.md` (the infrastructure cheat sheet) and
is the single source of truth for what the filesystem tools may touch.

- Capabilities per root: `read`, `write`, `deny`. Example:

  ```text
  ~/Projects        read write
  ~/Documents       read
  assistant-data/   read write
  ~/.ssh            deny
  ```

- Resolution rules:
  - Canonicalize the requested path first (expand `~`, resolve `..` and symlinks to a real absolute path) — capability checks run on the *resolved* path, not the literal argument.
  - Match against the **most-specific (longest-prefix) matching root**.
  - `deny` always wins: if the resolved path falls under any `deny` root, reject regardless of other matches.
  - A path matching no root is rejected (default-deny).
  - `write` does not imply `read` unless both flags are present on the root.

Tasks:

- [x] Backfill the Phase 2 bootstrap gap: `system/tools.md` was never added to first-startup template generation, so extend bootstrap to write a default `assistant-data/system/tools.md` whose allowlist grants `read write` on a dedicated `workspace/` sandbox only (the assistant's own identity/events/sqlite stay non-tool-writable; safe default-deny baseline)
- [x] Parse the allowlist (roots + capability flags) out of `system/tools.md` at startup into an in-memory policy structure
- [x] Implement a path resolver: canonicalize the requested path, find the longest-prefix matching root, and return the granted capability set (honoring `deny`-wins and default-deny)
- [x] Implement `read-file` (path → contents, with schema) — requires `read` on the resolved path
- [x] Implement `list-dir` (path → entries, with schema) — requires `read` on the resolved path
- [x] Implement `write-file` (path + contents → write, with schema) — requires `write` on the resolved path
- [x] Follow-on tools (the initial three were too sparse): `make-dir`, `delete` (recursive behind a flag; refuses to delete an allowlist root), `move`/rename (needs `write` on both ends), `file-info` (exists/type/size). All gated under existing `read`/`write` capabilities.

Tests:

- [x] Write tests for each filesystem tool with a mocked/temp filesystem
- [x] Write tests for the path resolver: out-of-root paths, `..` traversal, and symlink escape are all rejected
- [x] Write tests for per-root capabilities: a `read`-only root rejects `write-file`/refuses writes; a `deny` root rejects reads even if a broader root would allow them; longest-prefix root wins
- [x] Write tests for dry-run mode: assert no side effects occur, correct effect descriptor is logged

LLM tool use (multi-hop as of Phase 4b):

- [x] Let the LLM call a tool and continue the turn in one hop — a scope addition beyond the original Phase 4 list. The provider protocol returns `{:content :tool-calls}`; `:user/message` advertises the registered tools; a tool request becomes `:assistant/tool-call → :tool/invoke → :tool/result → ` a follow-up `:llm/invoke`. Multiple tool calls in one turn run sequentially, with the follow-up deferred until all have results. Streamed `tool_calls` are assembled in the OpenAI provider. (Phase 4b extended this to re-advertise tools on follow-up, enabling multi-hop chains like search → fetch → answer.)

(Tool-argument schema validation — enforcement + property tests — is carried
into Phase 4b, where LLM-supplied arguments to network tools make it matter
most. Phase 4 registers each tool's `:schema` and advertises it to the LLM but
does not yet validate args against it.)

---

## Phase 4b — Tool System (Network)

Goal: Extend the Phase 4 tool machinery with network-backed tools, reusing the
registry, effect type, dry-run, logging, and event-bus wiring already in place —
and harden the shared machinery with argument-schema validation carried over
from Phase 4.

Shared machinery:

- [x] Enforce tool-argument schemas in `:tool/invoke`: validate `:tool/args` against the registered `:schema` before executing; on failure emit a `:tool/result` error (`:type :tool/invalid-args`) and do not run the tool. Applies to all tools, filesystem and network.
- [x] Write property-based (test.check) tests for tool schema validation

Network tools:

- [x] Implement web search tool (DuckDuckGo or similar, no API key required initially)
- [x] Implement webpage retrieval tool: fetch + reduce to readable text/markdown (parse with a small library, not regex — strip scripts/styles/markup; raw HTML behind a `:format` flag; full main-content Readability is a later nice-to-have). Apply the domain/IP allow-deny + SSRF guard from [design-notes.md](design-notes.md) (resolve host → reject private/link-local ranges), which also covers the extraction approach.
- [x] Write tests for each tool with mocked HTTP

---

## Phase 4c — Tool System (YouTube Transcripts)

Goal: A transcript-retrieval tool for YouTube videos, reusing the Phase 4 tool
machinery. Split out from the network tools because it leans on a different
mechanism (a `yt-dlp` subprocess or a transcript API) with its own dependency
footprint and failure modes (no captions, age/region restrictions).

- [x] Decide and document the mechanism — `yt-dlp` subprocess vs a transcript API — and its dependency/runtime footprint
- [x] Implement the transcript tool: accept a URL or video id, return the transcript text
- [x] Surface the no-transcript / unavailable / restricted cases as clean `:tool/result` errors, not crashes
- [x] Write tests with the subprocess/HTTP boundary mocked

---

## Phase 4d — Command History

Goal: Improve terminal UX with persistent, navigable command history — up/down arrows cycle through past commands, history survives restarts.

Storage:

- [x] Extend first-startup bootstrap to create `assistant-data/history/history.edn` (empty file, same append-only EDN format as `events.edn`)
- [x] Define history entry schema: `{:history/id ... :history/text ... :history/timestamp ...}`
- [x] Load last 50 entries from `history.edn` at startup into `:ui/history` in runtime state

History persistence:

- [x] Implement `:history/append` effect type: appends a new entry to `history.edn` and updates `:ui/history` in runtime state
- [x] Wire `:history/append` into the `:user/message` handler — every submitted message appends to history
- [x] Deduplicate consecutive identical entries (skip append if the new text matches the most recent entry)

UI navigation (ephemeral, UI-local state — not in runtime db):

- [x] Track a navigation index and a "draft" buffer (text typed before first ↑ press) in UI component state
- [x] ↑ arrow: move backward through history, fill input buffer with that entry
- [x] ↓ arrow: move forward; when past the most recent entry, restore the saved draft
- [x] Any character typed while navigating resets the navigation index (treats it as a new command draft)

Tests:

- [x] Load fixture `history.edn` → assert entries parsed correctly and last 50 are loaded
- [x] Submit message → assert new entry appended to file and `:ui/history` state updated
- [x] Consecutive duplicate suppression: submitting the same text twice → assert only one entry added
- [x] Navigation state machine: assert ↑/↓ cycle correctly through entries and draft is preserved and restored

---

## Phase 4e — Multiline Input

Goal: Support multiline messages — both pasted from the clipboard and typed manually — without treating embedded newlines as premature submits.

Problems to solve:
- Pasting a multiline string currently fires one `:user/message` per line, which can cause unintended tool calls (e.g. pasting documentation triggers a cascade of LLM invocations)
- There is no way to insert a newline manually (e.g. Shift+Enter or Alt+Enter) to compose a multiline message before submitting

Input capture:
- [x] Intercept paste events: detect multi-line clipboard content and insert it into the buffer verbatim instead of dispatching each line as a separate submit
- [x] Add a manual newline key binding (Alt+Enter / Option+Return): insert `\n` into the input buffer without submitting
- [x] Enter alone still submits (existing behaviour preserved)

Buffer display:
- [x] Render the input buffer as a multi-line widget when it contains newlines (the input area grows or scrolls to accommodate the content)

Submission:
- [x] The full buffer (including embedded newlines) is dispatched as a single `:user/message` event on Enter

Tests:
- [x] Paste simulation: inject a multiline string into the buffer → assert single entry in `:ui/history`, single `:user/message` dispatched
- [x] Alt+Enter inserts newline without submitting
- [x] Enter on a buffer containing newlines dispatches the whole text as one event
- [x] Regression: single-line Enter submit path unchanged

---

## Phase 5 — Memory Retrieval

Goal: Make the assistant context-aware using retrieved memory. This phase focuses
on retrieval (reading) — automatic memory extraction (writing) is a Phase 6
background cognition concern.

### MEMORY.md — Always-Loaded Wisdom File

The original project vision distinguished two memory tiers:

- `MEMORY.md` — curated, always in context: key facts, decisions, lessons — the
  assistant's "permanent working memory" about the user and their world
- `memory/daily/` — high-volume episodic notes, subject to retrieval scoring

The roadmap collapsed these into one pool but they are meaningfully different.
`MEMORY.md` content should always be injected into the system message alongside
`identity.md` and `user.md` — never scored out by relevance decay. An episodic
note about a past conversation lives in the daily pool; a permanent fact like
"user is building a personal assistant in Clojure" belongs in `MEMORY.md`.

The assistant writes to `MEMORY.md` deliberately. Phase 6 background cognition
may also promote distilled wisdom there.

- [x] Add `assistant-data/memory/memory.md` template to first-startup bootstrap (minimal — just a header, empty content)
- [x] Extend `pa.storage.identity/load-all` to parse and return `memory.md` alongside the three identity files
- [x] Update `pa.llm.prompt/assemble` to inject `memory.md` content as an always-present system message section

### Schema Updates

The `memories` table was created in Phase 2 but is currently empty (smoke-test
data only), so migrations are free.

- [x] Change `created_at` column from TEXT to INTEGER (Unix epoch milliseconds) — cleaner for age-based decay arithmetic; update `record->row` and `row->record` in `pa.db.memory` accordingly
- [x] Add FTS5 virtual table: `CREATE VIRTUAL TABLE memories_fts USING fts5(id UNINDEXED, title, summary, tags)` in `pa.db.schema/init!`
- [x] Update `pa.db.memory/index!` to upsert into `memories_fts` alongside `memories` (use `INSERT OR REPLACE`)
- [x] Update `pa.memory.indexer/rebuild-memory-index!` to drop and recreate both `memories` and `memories_fts`

### Retrieval Query Schema

- [x] Define retrieval query spec: `{:query/text <string>, :query/types <keyword-set, optional>, :query/limit <int>}`

### Retrieval Functions

`pa.db.memory` already has `recent`, `by-type`, and `by-tags`. Add:

- [x] Implement `by-keyword`: FTS5 full-text search over `title`, `summary`, `tags`; returns records ordered by FTS rank
- [x] Implement relevance decay scoring function: `score = match_score * exp(-λ * age_days)`; `match_score` is 1.0 for keyword hits, 0.5 for recency-only; λ is a tunable config constant (start with a 30-day half-life)
- [x] Implement combined retrieval: union of recency + keyword result sets → apply decay scoring → deduplicate by id → return top-N

### `:memories` Coeffect

Retrieval is a side-effecting operation (SQLite read) and cannot happen inside a
pure handler. The coeffect injection step runs before the handler, has access to
the triggering event, and is the right place to call retrieval.

- [x] Add `:memories` coeffect injector to `pa.runtime.coeffects`: reads the `:event` coeffect for query text (`:content` of a `:user/message` event, empty string otherwise), calls combined retrieval, injects result as `{:memories [...]}` into the coeffect map
- [x] Register the `:memories` injector so it runs for `:user/message` events (either globally or as a per-handler interceptor)

### Wire into Prompt Assembly

- [x] Update `assemble-for` in `pa.runtime.handlers` to read `:memories` from the coeffect map instead of hardcoding `[]`
- [x] REPL verification: send a message about a topic with a prior memory record → confirm assistant references it without being told to

### Tests

- [x] Unit tests for `by-keyword` FTS with fixture memory records inserted into an in-memory SQLite db
- [x] Unit tests for combined retrieval: fixture records with varying age and keyword match → assert top-N ordering reflects decay scoring
- [x] Tests for relevance decay function: assert a record that is 60 days old scores lower than an identical record that is 1 day old
- [x] Test `:memories` coeffect injection: dispatch a `:user/message` event with a query term that matches a fixture record → assert `:memories` in the coeffect map is non-empty before the handler runs
- [x] Test `MEMORY.md` loader: fixture `memory.md` file → assert its content appears in the assembled system message
- [x] Test schema migration: `init!` creates both `memories` and `memories_fts`; `index!` writes to both; `rebuild-memory-index!` drops and recreates both

---

## Phase 6 — Scheduling & Background Cognition

Goal: Introduce time-based behavior and background work. Also introduces automatic
memory extraction as a background cognition job — the right granularity for
extraction is a session or time window, not a single message, so it lives here
rather than inline with every LLM response.

### Architecture: session-lifecycle engine (not a daemon)

This is a **session-based app** — the user launches it, works, and closes it. The
scheduler is an Integrant component like any other: `ig/init-key` fires overdue
jobs and starts the ticker loop; `ig/halt-key!` flushes end-of-session jobs and
stops the loop. No special decoupling needed — Integrant's own lifecycle is the
contract.

```text
ig/init-key :scheduler  → fire overdue/missed jobs, start in-session ticker
ig/halt-key! :scheduler → flush end-of-session jobs (extraction, consolidation)
```

### Migration path to a background daemon (superseded by Phase 11)

This section sketched the daemon migration as a future possibility. It is no
longer hypothetical: [Phase 11](#phase-11--coreui-split-daemon--wire-protocol)
commits to it, driven by the core/UI split rather than by reminders alone. The
sketch held up — `daemon-config` without `:pa.ui/terminal`, WAL mode, locking
around `events.edn` — and Phase 11 carries those items forward, with the IPC
step (item 4 below, hedged as "optional") promoted to the centerpiece: a
transit-over-WebSocket protocol serving several UIs, not just live
notifications to one.

Kept for the record, as originally written:

1. Add a `daemon-config` to `pa.config` — same `:scheduler`, `:storage/*`, and
   `:db/sqlite` components, just without `:pa.ui/terminal` and `:llm/provider`
2. Enable SQLite WAL mode for safe concurrent reads/writes from two processes
3. Add file locking around `events.edn` appends
4. Optionally add IPC if live notifications to an open session are needed —
   without it, overdue reminders still surface at next startup

No redesign of the scheduler component itself required.

> **Do now (Phase 6):** Enable SQLite WAL mode (`PRAGMA journal_mode=WAL`) in
> `pa.db.schema/init!`. No downside at single-process scale; avoids a schema
> change later.

Bootstrap prerequisites (gaps carried forward from earlier phases):

- [x] Add `tasks/scheduled/` to `pa.storage.fs/create-dirs!`
- [x] Add `HEARTBEAT.md` to the system template set
- [x] Enable SQLite WAL mode: `PRAGMA journal_mode=WAL` in `pa.db.schema/init!`

Scheduler:

- [x] Define scheduled task schema (`{:task/id :task/type :task/payload :task/fire-at :task/interval-ms}`)
- [x] Implement scheduler as an Integrant component; wired into dispatcher context
- [x] Implement startup catch-up: fire any tasks whose `:task/fire-at` has passed on `ig/init-key`
- [x] Implement in-session ticker: injectable `tick-ch-fn` for testability; defaults to `(async/timeout 60000)`
- [x] Implement reminder task type and `:reminder/create` tool
- [x] Implement periodic reflection job (`scheduler/periodic-reflection`, 24h heartbeat)
- [x] Integrate `HEARTBEAT.md` as a checklist loaded and registered on init
- [x] Persist scheduled tasks to `tasks/scheduled/` as EDN files
- [x] Move completed one-shot tasks to `tasks/completed/`; advance repeating tasks in-place
- [x] Expose scheduler state via `tap>` after each tick

Memory extraction (background job):

- [x] Implement `memory.md` wisdom writer (`pa.storage.memory-wisdom`): merge + deduplicate
      permanent facts; `rewrite!` for full replacement
- [x] Implement end-of-session extraction: triggered at `ig/halt-key! :pa.runtime/dispatcher`;
      LLM classifies conversation into ephemeral (→ `memory/daily/`) and permanent (→ `memory.md`);
      runs on a background thread with a 2-minute halt timeout; promise/latch keeps channel open
      until extraction completes
- [~] Session turn counter / threshold-based extraction: implemented then dropped — extract-on-halt
      is simpler and covers all session lengths
- [x] Implement wisdom consolidation job (`scheduler/consolidate-wisdom`, 7-day heartbeat):
      passes current `memory.md` bullets through LLM to deduplicate and merge; guarded against
      empty-response data loss

Scheduler tests:

- [x] Catch-up on init: tasks with past `:task/fire-at` fire immediately
- [x] Ticker: injected tick channel drives due-task dispatch
- [x] Reminder end-to-end: EDN on disk → `:reminder/due` dispatched → file moved to `tasks/completed/`
- [x] Extraction handler and effect tests; wisdom writer tests

---

## Phase 7 — Slash Command Framework

Goal: A robust, extensible foundation for slash commands — typed at the input,
parsed before the message reaches the LLM, and dispatched as first-class runtime
events. This phase builds the bedrock, an **interactive command selector** (a
completion popup that opens the moment `/` is typed, showing each command with a
usage hint — its possible values or argument shape), and the two argument kinds
needed by the first commands
(free-text and enum). Introducing the selector means the phase also builds the
reusable charm overlay/list UI. The `:select` *argument* picker (`/load` → a
dynamic list of choices) reuses that same overlay and is one small step away, but
its first real command, `/load`, additionally needs a **sessions** storage layer
that does not exist yet — so concrete `:select` commands remain deferred.

### Architecture principles

Consistent with the existing runtime — nothing bespoke:

- **Commands are events.** A parsed command becomes a runtime event with a
  registered handler that returns declarative effects — the same pipeline as
  `:user/message`. The UI never performs the command's side effect directly. This
  keeps commands observable, traceable, and replayable, and honours the thin-UI
  boundary (`pa.ui.*` dispatches events only).
- **Registry mirrors the tool registry.** `pa.commands.registry` is a
  runtime-mutable atom of `name → command-spec`, exactly like `pa.tools.registry`.
  Adding a command is one `reg-command` entry.
- **Parsing is pure and lives at the single input choke point.** Enter in
  `pa.ui.app` already turns the buffer into a `:user/message`; parsing branches
  there — a leading `/` routes to command handling, everything else stays the
  existing `:user/message` path, unchanged.

### The command spec

```clojure
{:command     "memory"
 :description "Append a note to the assistant's permanent memory"
 :arg-spec    {:kind :free-text :required true :placeholder "<text>"}
 :->event     (fn [args] {:event/type :memory/note :text (:text args)})}

{:command     "markdown"
 :description "Toggle terminal markdown rendering"
 :arg-spec    {:kind       :enum
               :values     ["on" "off"]         ; hint derives from these → "on | off"
               :current-fn (fn [db] (if (queries/setting db :markdown) "on" "off"))}
 :->event     (fn [args] {:event/type :settings/set :key :markdown :value (= "on" (:token args))})}

{:command     "model"
 :hint        "gpt5.4, gpt5-mini, …"            ; curated, overrides the derived hint
 :description "Switch the active LLM model"
 :arg-spec    {:kind :enum :values [...] :current-fn ...}
 :->event     (fn [args] {:event/type :settings/set :key :model :value (:token args)})}

{:command     "clear"
 :description "Clear the on-screen conversation (persisted events are kept)"
 :arg-spec    {:kind :none}                      ; no argument → blank hint
 :->event     (fn [_] {:event/type :conversation/clear})}

{:command     "reflect"
 :hint        "[topic]"                          ; curated: optional free-text
 :description "Ask the assistant to reflect now, optionally on a topic"
 :arg-spec    {:kind :free-text :required false :placeholder "[topic]"}
 :->event     (fn [args] {:event/type :cognition/reflect :topic (:text args)})}

;; :select — deferred (needs the sessions layer), shown for the full shape.
{:command     "load"
 :description "Load a previous conversation session"
 :arg-spec    {:kind       :select
               :options-fn (fn [db] (sessions/list db))   ; [{:label .. :value ..}]
               :placeholder "<session>"}          ; hint until options resolve
 :->event     (fn [args] {:event/type :session/load :id (:value args)})}
```

The selector renders each command as its name plus a right-aligned **usage hint**
— the command's possible values or argument shape (`on | off`, `<text>`,
`gpt5.4, gpt5-mini, …`). The hint **derives from the arg-spec by default**
(`:enum` → its `:values`; `:free-text`/`:select` → its `:placeholder`; `:none` →
blank); an optional `:hint` string overrides it when a curated or illustrative
label reads better — a long or open-ended value list like `/model`, or an
optional argument like `/reflect`. The fuller `:description` shows as a help line
for the currently-highlighted command (and in `/help`).

Argument kinds — the polymorphic part that covers the three input shapes:

- `:none` — no arguments (`/help`, `/clear`).
- `:free-text` — the rest of the line, verbatim, as one arbitrary string
  (`/memory Don't use this site to search for that`). Internal spacing preserved;
  no tokenization.
- `:enum` — a fixed set of allowed tokens, validated (`/markdown on|off`). A
  missing or unknown token yields a usage error; the command does not run. The
  spec carries `:values` (the ordered allowed tokens — which also communicate the
  format) and a `:current-fn` that reads the present value from runtime state.
  Once the command is recognised and a space typed (`/markdown ⎵`), the input
  renders the current value as **ghost/placeholder text** — e.g. a dim `on`. This
  tells the user both the shape of the argument (it's `on`/`off`, not
  `true`/`false`) and the value in effect right now, in one glance, before they
  type anything.
- `:select` — a dynamically-populated interactive argument picker (`/load` → list
  of saved sessions). The spec declares an `:options-fn` producing choices at
  invoke time; the chosen option resolves to an event. It reuses the same overlay
  component as the command selector below, so the widget cost is already paid by
  this phase — but its first concrete command, `/load`, needs a **sessions**
  storage layer that does not exist yet, so wiring `:select` end-to-end is
  deferred to the phase that adds sessions.

### Interactive command selector

The selector is not a follow-on affordance — it is how commands are discovered
and entered from the start. Typing `/` at the start of the input opens a
completion overlay (the popup in the reference screenshot): a scrollable list of
registered commands, each row showing the command name and a right-aligned usage
hint (its values / argument shape); the highlighted command's fuller
`:description` shows as a help line beneath the list. As more is typed (`/mar`) the list filters
by match on the command name; ↑/↓ move the highlight, Enter/Tab accepts the
highlighted command into the buffer (completing `/markdown ` so argument entry —
including the enum ghost-text placeholder — continues inline), and Esc dismisses.

This introduces one reusable charm surface — an **overlay list component** with
selection + keyboard focus — that both the command selector and the `:select`
argument picker share. It stays a thin client: the overlay reads from
`registered-commands` and, while open, edits only the UI-local input buffer and
its own ephemeral selection state (a small state machine, sibling to
`pa.ui.input`'s history navigation) — no runtime event is dispatched until the
completed command is submitted with Enter.

### Runtime settings store (new)

Static-toggle commands like `/markdown on` need mutable runtime settings, which
don't exist today — `pa.config` reads `config.edn` once at startup, read-only.
Introduce a `:settings` map in runtime state, changed only via the `:db` effect
through a `pa.state.transitions` fn (no direct mutation), and read by consumers
(view, prompt assembly) via `pa.state.queries`. Persisting settings back to
`<PA_HOME>/config.edn` is a later nice-to-have; in-session settings are enough for
the bedrock.

### Tasks

Parsing & registry:

- [x] `pa.commands.parse` — pure fn: input string → `{:command <name>, :raw-args <string>}` when it starts with `/` and names a registered command, else `nil` (a plain message). Handle bare `/`, unknown command, and leading whitespace.
- [x] `pa.commands.registry` — runtime-mutable atom plus `reg-command` / `registered-commands`, mirroring `pa.tools.registry`. Spec shape: `{:command :description :arg-spec :->event}` plus an optional `:hint` override.
- [x] Usage-hint derivation: a fn that returns a command's selector hint — `:hint` if present, else derived from the arg-spec (`:enum` → `:values` joined `on | off`; `:free-text` → `:placeholder`; `:none` → blank).
- [x] Argument resolution per kind: `:none`, `:free-text` (rest-of-line verbatim), `:enum` (validate against the allowed set). Invalid/missing args produce a structured usage error, not an event.
- [x] Enum placeholder: when the input is a recognised `:enum` command awaiting its argument (name + trailing space, no token yet), render the command's current value (`:current-fn`) as dim ghost/placeholder text in the input — conveying both the valid format (the `:values`) and the value currently in effect. Pure derivation from the model + registry; no new runtime state.

Command selector (interactive):

- [x] Overlay list component (new charm UI surface): a scrollable, keyboard-navigable list rendered above the input, with a highlighted row and a right-aligned hint column, plus a help line for the highlighted row. Built to be reused by the `:select` argument picker later. Lives under `pa.ui.*`.
- [x] Selector state machine (UI-local, ephemeral — sibling to `pa.ui.input`): open on leading `/`, track the filter text and highlight index, close on Esc/submit/deleting the `/`. Pure transitions where possible.
- [x] Filtering: match the typed prefix against `registered-commands` by command name; render name + usage hint per row (and the `:description` help line for the highlighted one); empty match state handled.
- [x] Keyboard handling in `pa.ui.app` while the selector is open: ↑/↓ move the highlight, Enter/Tab complete the highlighted command into the buffer (then normal argument entry continues, including the enum ghost placeholder), Esc dismisses. These keys are intercepted before the history-navigation and text-input paths when the selector is open.

Dispatch wiring:

- [x] Branch the Enter path in `pa.ui.app`: a recognised command builds its event via `:->event` and dispatches it (bypassing `:user/message` and the LLM); a non-command submits as today. An unknown `/x` or bad args surface an inline error/notification — never an LLM call.
- [x] Commands flow through the normal dispatch → coeffect → handler → effect pipeline; each command's target event has a registered handler returning declarative effects.

Runtime settings:

- [x] Add `:settings` to the initial runtime state (`pa.state.db`) and a `set-setting` transition in `pa.state.transitions` (mutated only via `:db`); expose a `setting` selector in `pa.state.queries`.
- [x] Provide the effect/handler path so a command can persist a setting change into runtime state via `:db`.

Example commands (exercise both argument kinds + the selector):

- [x] `/help` (`:none`) — lists registered commands and descriptions, read from the registry (a full-panel complement to the inline selector).
- [x] `/memory <text>` (`:free-text`) — appends the arbitrary text to permanent memory via the Phase 6 wisdom writer (`pa.storage.memory-wisdom`).
- [x] `/markdown on|off` (`:enum`) — toggles a `:markdown` runtime setting. (Actual markdown *rendering* in the terminal is a separate feature — this command only flips the flag.)
- [x] `/clear` (`:none`) — clears the in-session conversation view (dispatches an event; does not delete persisted events).

Extension points (designed, deferred):

- [x] Document the `:select` arg-spec contract (`:options-fn` → choices → resolved event) and how it reuses the overlay list component built here, so the phase that adds sessions can wire `/load` (and other pickers) without reworking the registry, selector, or dispatch. Note the remaining dependency: `/load` needs a **sessions** storage layer (save/name/restore conversations), which does not exist yet.
- [x] Note that the same overlay component could later back an `@`-style resource mention (the reference screenshot's original use) — out of scope here, but the widget is deliberately general.

### Tests

- [x] `pa.commands.parse`: `/memory foo  bar` → command with verbatim args; `/help` → `:none`; `hello` and `/unknown` → `nil` or usage error; bare-`/` and leading-whitespace edge cases.
- [x] Arg resolution: `:free-text` preserves internal spacing; `:enum` accepts allowed tokens and rejects others with a usage error; `:none` rejects surplus args.
- [x] Enum placeholder: with `:markdown` currently `on`, a model whose input is `/markdown ` (awaiting the token) exposes ghost text `on`; after `/markdown off`, the same input exposes `off` — asserting the placeholder tracks `:current-fn`.
- [x] Command selector (via `pa.ui.app` update + the selector state machine): typing `/` opens the overlay listing all registered commands with their usage hint; typing `/mar` filters to `markdown`; ↑/↓ move the highlight; Enter/Tab completes the highlighted command into the buffer; Esc dismisses; deleting the leading `/` closes it. A normal (non-`/`) line never opens the overlay (regression).
- [x] Usage-hint derivation: `/markdown` shows `on | off` (from `:values`), `/memory` shows `<text>` (from `:placeholder`), and a command with an explicit `:hint` shows that verbatim (overriding the derived value).
- [x] Dispatch branch (via `pa.ui.app` update): submitting `/markdown on` dispatches the command event and NOT `:user/message`; submitting a normal line still dispatches `:user/message` (regression).
- [x] Settings round-trip: `/markdown on` → `:db` transition sets `:settings :markdown` true; `queries/setting` reads it; a second `/markdown off` flips it back.
- [x] `/help` output enumerates exactly the registered commands.

---

## Phase 8 — Terminal Markdown Rendering

Goal: Render the assistant's markdown responses as styled terminal text —
headings, emphasis, lists, code, blockquotes, tables — behind the `:markdown`
runtime setting introduced in Phase 7. Phase 7 added the `/markdown on|off`
command and the flag but deliberately left *rendering* to this phase.

### Decisions (settled)

- **Scope: assistant turns only.** User turns stay plain — rendering a user's
  literal `*asterisks*` as italic would surprise. Only `:role :assistant`
  committed turns are markdown-rendered.
- **Default: on**, overridable via `~/.config/personal-assistant/config.edn`.
  The initial `:settings :markdown` defaults to `true`; a `:settings` map read
  from `config.edn` at startup overrides it (`{:settings {:markdown false}}`).
  This pulls a thin slice of the settings-persistence deferred in Phase 7 —
  config → initial `:settings` — into this phase.
- **Palette: keep the spike's** (cyan headings, magenta inline code, blue links)
  for now; revisit after final testing (note it overlaps the app's cyan accent).
- **Rendering cadence: on commit, cached** — see Performance below. No markdown
  work per streamed delta.

### Approach

Parse with **`io.github.nextjournal/markdown`** and walk the resulting
Clojure-data AST, emitting ANSI via `charm.style`. A spike lives on branch
`spike/markdown-render` (namespace `pa.ui.view.markdown`, demo
`dev/markdown_demo.clj`, run with `clojure -M:dev -m markdown-demo`) implementing
the core; this phase productionises and polishes it.

Why this library:

- It is a thin Clojure-data layer **over commonmark-java** (`org.commonmark`
  0.24 + GFM extensions: tables, strikethrough, task-lists, autolinks,
  footnotes). Solid CommonMark parsing with a light footprint — a few hundred KB
  of jars plus `data.json`, no JS engine. `md/parse` returns a recursive
  `{:type … :content [...]}` tree that maps almost 1:1 onto a renderer.
- Alternatives considered and rejected: raw **commonmark-java** (same parser but
  a Java visitor API rather than Clojure data); **flexmark-java** (heavier
  superset); shelling out to **glow** / **mdcat** (great output, but an external
  binary, a process spawn per render, and its own wrapping that fights our
  fixed-height frame). The JVM has **no `glamour` equivalent**, so a small custom
  renderer is the right call.

### Renderer design (`pa.ui.view.markdown`)

- Pure `(render md-string width)` → a charm-styled string wrapped to `width`.
- **Inline styling at the character level** — flatten inline nodes to a seq of
  `[char style-map]` pairs, then word-wrap measuring *visible* length. This keeps
  wrapping correct despite ANSI escapes and keeps punctuation attached across
  style runs (e.g. the `.` after inline `code` gets no stray space).
- Node coverage: headings, strong / em / inline-code / strikethrough / link,
  soft & hard breaks, bullet + numbered lists (nested), fenced code blocks,
  blockquotes, GFM tables, thematic breaks. charm supports
  `:bold :italic :underline :faint :reverse`; strikethrough falls back to faint
  (no SGR 9).

### Integration (behind the Phase 7 toggle)

- `conversation-content` tags each **committed assistant** turn with the
  `:markdown` setting (`queries/setting db :markdown`); `render-turn` routes
  flagged, non-tool content through `markdown/render` instead of `wrap-text`.
  Non-assistant (user) and tool turns are never tagged.
- The **live stream and pending turns are never tagged**, so a half-open fenced
  block mid-stream cannot garble the preview — markdown applies only once a turn
  commits. Tool output keeps its existing collapsed rendering.
- Tagging guards on `map?` so non-map sentinel conversation entries are left
  untouched.

### Performance (rendering cadence & caching)

`refresh-conversation` runs on **every `:llm/delta`** (`pa.ui.app`), and
`conversation-content` rebuilds the whole conversation string each time — so
without care, every prior committed turn's markdown would be re-parsed on every
streamed token (O(turns × deltas)). Markdown parsing is far heavier than the
current `wrap-text`, so this must be cached.

- Render markdown **only when a turn commits**; the in-flight streamed turn stays
  **plain** (cheap) and is re-appended each frame.
- **Cache the rendered committed block** and reuse it during streaming, appending
  the plain streaming turn on top — zero markdown work per delta.
- **Invalidate the cache** when: a new turn commits, the terminal **resizes**
  (width changes → re-wrap), or the `:markdown` setting toggles. Cache key is
  therefore `[committed-conversation width md?]`.
- The cache lives in the **model / `refresh-conversation` path**, so `pa.ui.view`
  stays pure. (Per-*turn* caching keyed by `[content width]` is a further
  optimization if history grows large, but a single committed-block cache is
  enough for now.)

### Findings (from the spike)

- Frame height stays exact with markdown on — the renderer wraps to `text-width`,
  so the fixed-height layout math is unaffected.
- A soft line break (a single `\n` inside a paragraph) parses to a `:softbreak`
  node with no content; it must render as a space or adjacent words merge
  ("wrapped tothe"). Handled in the spike.
- The rendered bullet glyph differs by codepoint from a hand-typed `•`; tests
  should assert on the marker *transformation* (raw `-` gone, text kept), not the
  exact glyph.
- Hand-written ANSI escapes are fragile — a raw ESC (0x1b) byte is easy to drop
  in an edit, printing literal `[2m`. Use `\u001b` string literals, never raw
  bytes. The renderer goes through `charm.style`, which is safe; this applies to
  any bespoke SGR.

### Caveats & polish (improvements to make)

- **Code blocks**: the fenced-language line is not gutter-aligned with the code
  lines; align it (and consider a bordered box like the selector overlay). No
  syntax highlighting — there is no good JVM/TUI highlighter, so map a few
  languages to simple ANSI or leave code plain.
- **Tables**: cells render as plain text (no inline styling inside cells) and do
  not truncate to width, so a wide table can overrun the box. Add per-cell inline
  rendering and width-aware column sizing / truncation.
- **Links**: styled text is shown without the URL; optionally append the href
  faintly, or emit OSC-8 hyperlinks where the terminal supports them.
- **Task lists** (`- [ ]` / `- [x]`) and **footnotes** parse but are not rendered
  specially yet.
- Consider graceful handling / a cap for pathological input (deeply nested lists,
  enormous tables).

### Tasks

v1 (this phase):

- [x] Promote `pa.ui.view.markdown` from the spike branch: the AST-walking
  renderer with character-level inline wrapping. (Reimplemented clean from the
  spike as a reference, not cherry-picked.)
- [x] Add `io.github.nextjournal/markdown` to `deps.edn`. (0.7.225)
- [x] Wire into `conversation-content` / `render-turn` behind `:markdown` —
  **committed assistant turns only**; user, live stream, pending, and tool output
  unaffected; `map?` guard on tagging.
- [x] Default the `:markdown` setting to `true` (`pa.state.db`); read a
  `:settings` map from `config.edn` at startup and merge it over the defaults so
  users can set `{:settings {:markdown false}}`. (via `:system/settings-loaded`)
- [x] Caching: render markdown only on commit; cache the rendered committed block
  in the model / `refresh-conversation` path, invalidated by
  `[committed-conversation width md?]` (new commit, resize, toggle). No per-delta
  markdown parsing.

Deferred polish (pulled into this phase — scope was "everything"):

- [x] Code-block polish: align the language line; optional bordered block. (language
  line gutter-aligned; bordered box left as the "optional" no-op)
- [x] Table polish: inline-styled cells; width-aware column sizing + truncation.
- [x] Link polish: faint URL appended after the label (OSC-8 not used).
- [x] Render task-list items and footnotes.

### Tests

- [x] `pa.ui.view.markdown/render` (assert on ANSI-stripped output): headings;
  emphasis (markers consumed, text kept); inline code; lists (marker transformed,
  nesting preserved); fenced code block; blockquote gutter; table alignment;
  thematic break. (plus task-list, footnote, link URL — `pa.ui.view.markdown-test`)
- [x] Wrapping: long paragraphs wrap to width; soft breaks become spaces; a word
  longer than the width hard-splits without overrunning the box.
- [x] Integration (`conversation-content`): `:markdown` on renders committed
  **assistant** turns; a user turn with markdown syntax stays literal; off shows
  raw source; the live stream is never markdown-rendered even with the setting on;
  frame height unchanged.
- [x] Default & config: `:markdown` defaults on; a `config.edn`
  `{:settings {:markdown false}}` disables it at startup.
- [x] Caching: the committed block is rendered once across many deltas (no
  re-parse per delta); a width change (resize) invalidates and re-wraps; toggling
  `:markdown` invalidates.
- [x] Non-map conversation entries do not crash the tagging path (regression).

---

## Phase 9 — MCP Support

Goal: Let the assistant connect to external MCP (Model Context Protocol) servers
over stdio, exposing their tools, resources, and prompts through the existing
tool and command machinery instead of new bespoke machinery — matching the
shape of Claude Code's own MCP support (tools, resources, prompts; JSON config).
`design-notes.md`'s "MCP / no-code tools" section sketched this back in Phase 4:
the tool registry is already runtime-mutable, so wiring an MCP server becomes
"add a config entry," not "write code." **playwright-mcp** is the first server
wired end-to-end.

Out of scope for this phase: remote transports (SSE/HTTP) — only local stdio
servers, which covers playwright-mcp and most local MCP servers; deferred to
[ideas-backlog.md](ideas-backlog.md) if a remote server is ever needed.

### Architecture principles

- **MCP calls still flow through `:tool/invoke` → `:tool/result`** — the same
  observability, dry-run, structured logging, and replay guarantees as native
  tools (fs, web, YouTube). No hidden execution path.
- **Own policy family.** `pa.tools.mcp.policy` is a sibling to
  `pa.tools.fs.policy`, not a generalization of it — an MCP servers allowlist
  (trusted servers only), config-shaped rather than path-shaped, and sourced
  from `config.edn` (see below) rather than a dedicated file.
- **Session-lifecycle component**, matching the Phase 6 model: connect (spawn +
  handshake + register tools/prompts) on `ig/init-key`, disconnect (close
  stdin, terminate the process) on `ig/halt-key!`. No daemon, no background
  reconnection loop.
- **Namespaced by server.** Tool, prompt, and resource identifiers are
  qualified by server name (`:mcp-playwright/browser_navigate`) so two servers
  can't collide and provenance is visible in logs, `/help`, and the tool
  advertisement sent to the LLM.
- **Degrade, don't crash.** A server that fails to connect (missing binary,
  handshake timeout, malformed config) simply contributes no tools/resources/
  prompts — it never blocks app startup or takes down other servers. Enabled
  servers connect concurrently.

### Configuration (`config.edn`)

Claude Code's server config (`.mcp.json`, an `mcpServers` map of name →
`{command, args, env}`) translated to EDN and folded into the existing user
settings file — a new `:mcp` key alongside the `:llm`, `:portal`, and
`:settings` keys `config.edn` already carries, read through the same
`#setting [path]` aero plumbing `resources/system.edn` already uses (no new
config-loading machinery):

```clojure
;; <PA_HOME>/config.edn
;; :enabled? false keeps a configured server inert until you opt in —
;; connecting spawns a real subprocess and, on first run, may download a
;; package over the network.
{:mcp {:servers {:playwright {:transport :stdio
                              :command   "npx"
                              :args      ["-y" "@playwright/mcp@latest"]
                              :env       {}
                              :enabled?  false}}}}
```

- [x] Add a commented `:mcp {:servers {...}}` example block (the `:playwright`
  entry above, `:enabled? false`) to `resources/templates/config.edn`,
  matching the existing commented `:llm`/`:portal`/`:settings` blocks — no new
  template file or bootstrap change needed.
- [x] Wire `:tool.mcp/policy` into `resources/system.edn`:
  `{:servers #setting [:mcp :servers]}`, mirroring how `:llm/provider` and
  `:pa.observability/portal` already pull their config out of `config.edn`.
- [x] `pa.tools.mcp.policy` — `ig/init-key` normalizes and validates the
  `:servers` map handed in via config into
  `{:servers {name -> {:transport :command :args :env :enabled?}}}`. A missing
  `:mcp` key yields no servers (same default-deny spirit as `tools.md`); a
  malformed entry is dropped with a warning, not a startup crash.

### JSON-RPC / stdio transport

- [x] `pa.tools.mcp.client` — spawn a server subprocess via `ProcessBuilder`
  (`:command` + `:args` + `:env`, stderr piped to logs), write/read
  newline-delimited JSON-RPC 2.0 messages over stdin/stdout. A dedicated
  reader thread demuxes responses to in-flight requests by numeric id via
  promises (the same async-hop shape already used for `:llm/invoke` and
  `:extraction/classify` in `pa.runtime.executor`).
- [x] Implement the MCP `initialize` handshake (`protocolVersion`,
  `clientInfo`, `capabilities`) → capture the server's declared capabilities
  (`tools`, `resources`, `prompts`), then send `notifications/initialized`.
- [x] Implement `tools/list`, `tools/call`, `resources/list`,
  `resources/read`, `prompts/list`, `prompts/get` as thin JSON-RPC
  request/response wrappers over the transport.
- [x] Per-server connect timeout (config, default e.g. 15000ms). All enabled
  servers connect concurrently at startup; a timed-out or erroring handshake
  logs a warning and leaves that server disconnected without delaying the
  others or the app.
- [x] Clean shutdown: close stdin (EOF signal), wait briefly for the process
  to exit, then `.destroyForcibly` if it hasn't. Invoked per connected server
  from `ig/halt-key!`.

### Integrant component

- [x] `:mcp/registry` — `init-key` takes `{:policy #ig/ref :tool.mcp/policy}`,
  connects to every enabled server concurrently, and for each successful connection
  registers its tools and prompts (below) and caches its resource/prompt
  listings; `halt-key!` disconnects every connected client. Wired into
  `pa.runtime/dispatcher`'s ctx map alongside `:tool.fs/policy` so tool,
  resource, and prompt fns can reach the live clients.

### Tools

- [x] `pa.tools.mcp` — for each connected server, translate every `tools/list`
  entry (`name`, `description`, `inputSchema`) into a `reg-tool` call under
  `:mcp-<server>/<tool-name>`. The registered `:fn` proxies to `tools/call` on
  that server's client; an MCP error response is thrown as `ex-info`
  (`{:type :mcp/tool-error}`) so it surfaces as a normal `:tool/status :error`
  result, identical to a native tool failure.
- [x] `inputSchema` (JSON Schema) is used directly as the tool's `:schema` —
  `pa.tools.registry/validate-args` already speaks JSON-Schema-shaped EDN, so
  only JSON→EDN keywordization is needed, no schema translation.
- [x] No further wiring needed for LLM tool-calling: `registry/advertise`
  already enumerates the whole registry, and the Phase 4b multi-hop tool-call
  loop is tool-source-agnostic — MCP tools chain exactly like native ones.

### Resources

- [x] `pa.tools.mcp/list-resources` / `read-resource` — thin wrappers
  returning `{:uri :name :mime-type :content}` per connected server.
- [x] `@`-mention affordance in the terminal input — the extension point
  Phase 7 flagged (the overlay list component "could later back an `@`-style
  resource mention") but didn't build. Typing `@` opens the same overlay used
  by the command selector, populated from every connected server's
  `resources/list` (rows labelled `server:uri`); selecting one reads the
  resource and inserts its content into the outgoing message as attached
  context — not a tool call.
- [x] Reuses the Phase 7 selector state machine — generalized over a *source*
  rather than forked, since it was hardwired to `/` and the command registry.
  `@` triggers it the same way `/` does in `pa.ui.app`, sharing filter/
  highlight/Esc mechanics; the Phase 7 tests carry every original assertion
  through the command source.

### Prompts

- [x] `pa.tools.mcp/list-prompts` / `get-prompt` — thin wrappers; `get-prompt`
  returns the server-rendered message list for the given arguments.
- [x] Each connected server's prompts are registered as dynamic slash commands
  (`reg-command`) at connect time, named `<server>.<prompt-name>` — the
  concrete realization of the `:select`-picker extension point Phase 7
  documented but left unbuilt. A prompt with zero or one *required*
  argument maps to `:none` / `:free-text` respectively (the single argument's
  value passed straight through, optional arguments omitted); prompts with 2+
  required arguments are a documented, deferred limitation. Keyed on required
  rather than declared arguments because a prompt with one required and one
  optional argument is perfectly usable with a single value — counting declared
  arguments would refuse it for no reason.
- [x] `->event` for an MCP-prompt command dispatches a new
  `:mcp/prompt-invoke` event; its handler calls `get-prompt`, appends the
  returned messages to the conversation, and continues the turn via
  `:llm/invoke` — the same path a normal `:user/message` turn takes.

### playwright-mcp — first supported server

- [x] Ship the `:playwright` entry in the `config.edn` template as specified
  above — present but commented out and `:enabled? false` by default, so no
  subprocess spawns or network downloads happen until a user opts in.
- [x] REPL/manual verification: flip `:enabled? true`, start the system,
  confirm `registered-tools` includes the `:mcp-playwright/*` tools
  (`browser_navigate`, `browser_click`, `browser_snapshot`, …), and a
  tool-calling turn ("open example.com and tell me the page title") completes
  end-to-end through `:tool/invoke` → `:tool/result`.

### Tests

- [x] `pa.tools.mcp.policy` — fixture `:servers` config map → assert
  servers/`enabled?`/malformed-entry-dropped behavior.
- [x] `pa.tools.mcp.client` — JSON-RPC framing round-trip (request →
  correlated response) against a fake stdio pair (`PipedInputStream`/
  `PipedOutputStream` standing in for a server), not a real subprocess.
- [x] Handshake test: fixture `initialize` response → capabilities parsed
  correctly; a timed-out handshake marks the server disconnected without
  throwing or blocking other servers.
- [x] Tool registration test: fixture `tools/list` response → each tool is
  `reg-tool`'d under its namespaced key with the JSON Schema carried through
  as `:schema`.
- [x] Tool proxy test: `:tool/invoke` on an `:mcp.*` tool → fake client
  returns a `tools/call` result → assert `:tool/status :ok`; an MCP error
  response → assert `:tool/status :error`.
- [x] Resource listing/read tests against a fake client; `@`-mention selector
  test (mirrors the Phase 7 `/` selector tests): typing `@` opens the overlay
  populated from fixture resources, selecting one inserts its content into
  the input buffer.
- [x] Prompt registration + dispatch test: fixture `prompts/list` → commands
  registered; invoking one dispatches `:mcp/prompt-invoke` → handler calls
  `get-prompt` and feeds the returned messages into `:llm/invoke`.
- [x] Startup resilience test: one configured server that fails to connect
  (bad command) does not prevent other enabled servers from connecting or the
  system from starting.

---

## Phase 10 — Session Management

Goal: Make a *session* a first-class, named, persistent object rather than an
implicit consequence of how long a process happened to run. Today there is one
`<PA_HOME>/events/events.edn` — a single append-only log that has been growing
since Phase 2 and is already ~5MB. Every conversation the assistant has ever
had lives in it, undifferentiated, and "the session" means nothing more precise
than "whatever this process appended". That is tolerable while a process *is* a
session and gets thrown away in an hour. It stops being tolerable the moment
you want to find the conversation from three weeks ago, resume it, or answer
the question Phase 11 has to answer anyway: when a daemon runs for a month,
what exactly is being extracted, and from where?

This phase comes before the core/UI split deliberately. The split leaves
extraction with no trigger — it hangs off process exit today — and the roadmap
entry for it can only offer a debounce window as a proxy for a session
boundary. Sessions make that boundary real: extraction runs against a session
that has actually ended, not against a timer standing in for one. Doing it
first means the split inherits an answer instead of a placeholder.

**Model**

- A session is a directory under `<PA_HOME>/events/` holding its own
  `events.edn` plus a `session.edn` metadata sidecar.
- A session is created lazily — on the *first user message*, not on connect. A
  client that attaches and sits idle creates nothing, so there are no empty
  directories to garbage-collect.
- A live session accumulates into a provisional directory whose name is not yet
  meaningful. It is *saved* — renamed to its final content-derived name — on
  `/save` or on quit.
- Naming is generated from the conversation's content, because search across
  sessions is the whole point of splitting them up. A directory called
  `2026-09-04T14-32-sqlite-wal-and-write-locks` is findable with `ls` and
  `grep`; a UUID is not.
- Exactly one session is active at a time. `/load` swaps which one, and the
  conversation in runtime state is replaced by that session's replay.

Out of scope: concurrent sessions (one is active, period — the multi-client
question of what `/load` means with two clients attached belongs to Phase 11,
which is where multiple clients first exist); branching or forking a session;
cross-session search beyond what filenames and `session.edn` give you for free
(semantic search over sessions is a Phase 13 memory concern, not a storage
one); and any migration of memory records already extracted under the
single-log regime.

### Storage layout & the `:storage/events` seam

The seam is already in the right place and this is the cheap part.
`pa.storage.events` computes one path at `ig/init-key` and hands
`:append-event!` into the dispatcher ctx (`pa.runtime.dispatcher`);
`pa.runtime.replay/replay` already takes a path. Sessions make that path
mutable at runtime rather than fixed at init.

- [x] Define the on-disk layout: `<PA_HOME>/events/<session-dir>/events.edn`
  plus `<PA_HOME>/events/<session-dir>/session.edn`. Provisional sessions live
  under the same parent with a reserved prefix (e.g. `.live-<timestamp>`) so a
  listing can tell saved from unsaved without opening anything.
- [x] `session.edn` metadata: `{:session/id :session/title :session/slug
  :session/created-at :session/ended-at :session/message-count
  :session/tags :session/summary}`. The sidecar exists so listing and searching
  sessions never has to parse a multi-megabyte `events.edn` — `/load`'s picker
  reads N small files, not N large ones.
- [x] Rework `:storage/events` so the active path is held in an atom rather than
  closed over at init: `{:path-fn :append-event! :switch! :current}`. Every
  existing caller goes through `:append-event!` already, so the dispatcher ctx
  does not change shape.
- [x] Lazy creation: the first `:user/message` in a process with no active
  session creates the provisional directory and writes an initial
  `session.edn`. Connecting, or dispatching a system/scheduler event, does not.
- [x] Scheduler-originated events are **not** session events and are not
  written to a session log. A session log exists to be replayed into
  `:conversation`, and no scheduler event contributes to it: `:reminder/due`
  adds a notification, `:task/{schedule,advanced,completed}` and
  `:tasks/loaded` move `:tasks/scheduled`, and
  `:scheduler/{periodic-reflection,consolidate-wisdom}` fire effects that write
  memory files. Replaying them would also duplicate a source of truth that
  already exists — task state is durable in `<PA_HOME>/tasks/`
  (`pa.scheduler.tasks/write-task!`, `delete-task!`) and restored by
  `:tasks/loaded` at init, so a session log replaying them could disagree with
  the directory. "First user message opens a session" therefore leaves nothing
  homeless: with no session active, scheduler events run against runtime state
  and touch no log at all.
  The one thing this drops is a fired-but-undismissed `:reminder/due`
  notification, which today lives only in the db and dies with the process.
  That is accepted, not overlooked: it stays in memory and is lost on restart.
  If it ever should survive one it belongs next to tasks as durable global
  state — the same reasoning that renames it `:notifications/pending` in Phase
  11, because it is a fact about the world rather than part of any conversation
  — and never inside whichever session happened to be open when it fired. See
  [ideas-backlog.md](ideas-backlog.md).
- [x] Correct the Phase 11 premise that "the scheduler can advance the
  conversation with nobody connected" while doing this: nothing scheduled
  writes to `:conversation` today. If a proactive assistant turn is ever added,
  that is the change that reopens this decision, and it should say so.
- [x] The existing `<PA_HOME>/events/events.edn` is deleted by hand, once,
  outside the app. No migration, no import, and — the part that matters for the
  code — **no existence check anywhere**: nothing may probe for it, skip it,
  warn about it, or clean it up. A one-line compatibility check is exactly the
  kind of thing that outlives the file by years, and there is nothing to
  preserve: its memories were already extracted into `<PA_HOME>/memory/` and
  the SQLite index, and nothing reads it back except a whole-file replay. The
  session code path knows only about session directories.
- [x] Make the directory name itself the discriminator, so recovery is a
  listing rather than a bookkeeping problem: a provisional session is
  `.live-<start-timestamp>` and a saved one is
  `<start-timestamp>-<content-slug>`. The leading dot keeps unsaved work out of
  ordinary listings and globs, and the two shapes cannot be confused by
  anything that scans the events directory.
- [x] Crash recovery on startup: scan `<PA_HOME>/events/` for `.live-*`
  directories. Each one is a session that was never closed, and its content is
  all there — promote it by running the normal naming pass over its
  `events.edn` and renaming it, exactly as a clean quit would have. Recovery is
  therefore the same code path as saving, not a second one. As built it is the
  whole closing path, so a recovered session has its memories extracted too.
- [x] A promoted session must not be silently resumed as the active one: it is
  saved and closed, and the client starts fresh or picks it with `/load`.
  Resuming a crashed session automatically means a crash loop reopens the same
  directory every boot.
- [x] Handle several `.live-*` directories at once — a crash, then another
  crash — by promoting each in turn, oldest first. Startup must never assume
  there is at most one.
- [x] Guard the promotion against a live session in another process: with Phase
  11 a daemon and a REPL can both be running, and one process must not rename
  the directory the other is appending to. The single-instance lock Phase 11
  introduces is the eventual answer; until then, skip a `.live-*` directory
  whose `events.edn` has been modified within the last few minutes.

### Naming

- [x] Generate the session name from its content with a single LLM call
  producing a short kebab-case slug plus a one-line title, prefixed with the
  session's start timestamp for sortability:
  `2026-09-04T14-32-sqlite-wal-and-write-locks`.
- [x] **Superseded** by design decision 1 in
  [requirements.md](2026-09-04-session-management/requirements.md): naming is
  its own small LLM call, so that `/save` can name a session without extracting
  memories from a conversation that is not over. The original item: ~~Fold
  naming into the extraction pass rather than adding a second LLM call.~~
  Extraction (`pa.memory.extraction`) already reads the whole conversation at
  exactly the moment a session ends and already produces a title and summary
  for its ephemeral/journal record — naming is one more field in that response,
  not a separate round trip.
- [x] Deterministic fallback when the LLM is unavailable or the conversation is
  too short to name: timestamp plus the first few words of the opening user
  message. A session must always end up saved; naming failure degrades the
  name, never the durability.
- [x] Collision handling on rename — same slug, same minute — and slug
  sanitation (length cap, filesystem-safe characters, no leading dot, which
  would collide with the provisional prefix).

### Commands

- [x] `/save [name]` — end the current session's provisional state and rename it
  now, with an optional explicit name overriding generation. The session stays
  active and keeps appending afterwards; `/save` is a checkpoint, not a close.
  On a session already saved, `/save <name>` renames it.
- [x] `/load` — open the Phase 7 selector overlay over saved sessions, reusing
  `pa.ui.selector.state` through a new `pa.ui.selector.sources/session-source`
  rather than forking the overlay, exactly as MCP resources did in Phase 9.
- [x] `/load <name>` — non-interactive form, matching how the other commands
  behave with an argument.
- [x] Loading a session: save the current one first, replay the target's
  `events.edn` through `pa.runtime.replay/replay` into `:conversation`, and
  switch `:storage/events` to append there. New events extend the loaded
  session — resuming, not copying. As built, the switch is immediate and the
  outgoing session is extracted, named and saved in the background, so changing
  sessions does not wait on two LLM calls; an exit waits for it instead.
- [x] `/sessions` — list saved sessions with title, date, and message count,
  straight from the `session.edn` sidecars.
- [x] `/new` — end the current session and start a fresh one without leaving the
  client, since after `/load` there is otherwise no way back to a blank slate.

### Session lifecycle & extraction

- [x] Save on quit: the existing quit path (`:app/quit-requested` →
  `:extraction/run` with `:quit? true`) becomes the natural place to finalize —
  the rename happens on its completion. (Extraction and naming are two calls,
  not one pass; see Naming.)
- [x] Keep the double-run guard: `/save` followed by quit must not extract
  twice, and a session already named is renamed only if its name was
  provisional. As built, the guard is a count of extracted turns in
  `session.edn`, so a resumed session extracts only what was added to it.
- [x] Make extraction session-scoped rather than process-scoped: it reads the
  active session's events, not `:events/recent` or a global log. This is the
  item Phase 11 was going to approximate with a debounce, resolved here instead.
- [x] Add session provenance to extracted memories: `pa.memory.records` has no
  source field today, so a memory cannot be traced back to the conversation it
  came from. Add `:memory/session-id` and write it through the extraction path
  into the SQLite index (`pa.db.schema`, `pa.db.memory`), so "why does it
  believe this?" has an answer. This covers journal records; permanent facts in
  `memory.md` are plain strings and carry no source.

### Runtime state

- [x] Add `:session/current` to `pa.state.db/initial-db` — id, title, path, and
  whether it is still provisional — with transitions in
  `pa.state.transitions` and a query in `pa.state.queries`. The UI needs it for
  the header, and Phase 11 needs it in the projected snapshot.
- [x] Show the active session in the TUI header (`pa.ui.view.layout`), beside
  the model name. An unsaved session should look unsaved.

### Tests

- [x] Layout round-trip: append into a provisional session, save it, and
  `load-events` from the renamed directory returns the same events.
- [x] Lazy creation: connecting and dispatching non-user events creates no
  directory; the first `:user/message` creates exactly one.
- [x] `session.edn` round-trip, including `Instant` fields surviving as they do
  in `events.edn`.
- [x] Naming: a fixture conversation produces a sanitized, timestamp-prefixed
  slug; an LLM failure falls back deterministically and still saves; a slug
  collision resolves without overwriting.
- [x] `/load` replays the target session into `:conversation` and subsequent
  events append to that session's log, not the previous one.
- [x] `/load` saves the outgoing session first — no events are stranded in a
  provisional directory by switching away.
- [x] Extraction is session-scoped: two sessions in one process extract
  separately, and neither sees the other's events.
- [x] Memory provenance: an extracted memory carries `:memory/session-id` and
  the SQLite row round-trips it.
- [x] Scheduler events touch no session log: with a session active, firing a
  reminder and advancing a task leave its `events.edn` byte-identical; with no
  session active, both still work and create no directory.
- [x] Crash recovery: a `.live-*` directory left behind is promoted to a named
  session on startup, using the same naming path a clean quit uses; two of them
  are promoted oldest-first; and a promoted session is not resumed as active.
- [x] Recovery skips a `.live-*` directory whose `events.edn` was modified
  moments ago, so a second process does not rename a session another process is
  still writing.
- [x] Naming shapes are unambiguous: a provisional directory never matches the
  saved pattern and a saved one never matches the provisional pattern.
- [x] Quit path: quitting saves and names the session exactly once, and a
  `/save` immediately before quit does not produce a second extraction.

---

## Phase 11 — Core/UI Split (Daemon + Wire Protocol)

Goal: Separate the core from the terminal UI so several UIs — the existing TUI
now, a desktop and a mobile client later — attach over a wire protocol to one
long-lived core process holding a single conversation. The protocol is not new
machinery: the UI's contract with the core is already `dispatch!` in, three
`core.async` streams out (`pa.ui.subscribe`), and this phase serializes exactly
that contract rather than inventing a second execution path.

The daemon is also strictly better than the session model for Phase 6's
scheduler: today a reminder only fires if the TUI happens to be running. With a
core process, the scheduler fires regardless, the notification sits in runtime
state, and it's there for whoever connects next — a phone at 9am picking up a
reminder that came due overnight. This supersedes the "Migration path to a
background daemon" sketch in Phase 6.

Out of scope for this phase: multiple users or multiple concurrent
conversations — the core db stays a single global atom, and every client is a
view onto the same session; remote/off-machine access (TLS and real tokens are
a backlog item — this phase binds to loopback with a shared secret);
non-Clojure clients (the wire format assumes transit, see below); and building
the desktop or mobile client itself. Delivery is out of scope too, and worth
stating because Phase 6's "fires regardless" invites the opposite reading: a
reminder coming due with nobody attached is *recorded*, not pushed. There is no
OS notification and nothing in the tree to build one on — it surfaces when
someone next connects. The deliverable is the seam plus the TUI
converted to a client of it — proving the seam with one real consumer.

The decisions this section leaves open were settled on 2026-12-25 and are recorded in
[the phase's requirements](2026-09-04-core-ui-split/requirements.md#decisions-settled-in-group-1).
Where the two differ, the requirements win: `:session/extract` and `:history/page` are dropped,
`:session/hello` is `:client/hello`, and the module split comes first rather than last. The
messages as built are described in `protocol/src/pa/protocol.cljc`: what a person types is one
`:input/submitted` event, and the commands and MCP resources are part of the hello rather than
ops of their own.

### Architecture principles

- **One user, one conversation, one db.** `pa.state.db/db` stays a single
  global atom with no session keying. Connections are subscribers, not
  sessions. Concurrent `:user/message` from two clients is already serialized
  by the dispatcher's single go-loop, so turn ordering is correct for free.
- **Events in, state out; ops for everything else.** Pure event/state doesn't
  cover the initial snapshot, history pagination, the command list, or
  extraction on the way out — those are request/response and get an
  explicit correlated op kind rather than being smuggled through events.
- **All clients are Clojure or ClojureScript**, so the wire is transit: the
  namespaced-keyword event maps that already flow through `dispatch!` cross the
  socket unchanged, `Instant` survives, and there's no translation layer. A
  native (Swift/Kotlin) client would require a string-keyed JSON envelope
  instead; that's an explicit non-goal, and reversing it later is a migration.
- **Core never requires a UI namespace.** The forcing function is the
  dependency list, not discipline: `core/deps.edn` must not contain
  `de.timokramer/charm.clj`. If core compiles and its tests pass without it,
  the boundary is honest.
- **Per-connection backpressure.** A slow or wedged client drops its own
  frames; it must never stall the dispatcher go-loop that every other client
  depends on. Same sliding/dropping buffer discipline the in-process UI
  already uses, applied per connection.

### Prerequisite: process-lifetime hygiene

A session-scoped process tolerates unbounded in-memory growth because it exits
in an hour. A core process that runs for weeks does not, and the same code
becomes a leak. None of this is protocol work — it's the category of bug the
daemon creates, and it's cheaper to sweep before the split than to debug
through a socket afterwards.

- [x] Cap `:events/recent` (`pa.runtime.dispatcher/process-event!` conjes every
  event forever, and those events carry full payloads — LLM responses and tool
  results — because handlers pass the whole event to `:event/store`). Keep a
  bounded tail (~500) for cheap REPL inspection. Note the tradeoff explicitly:
  in-memory `replay` over `:events/recent` currently spans the whole session;
  capped, a full replay goes to disk instead. That's already supported —
  `pa.runtime.replay/replay` takes an event seq, so
  `(replay initial-db (storage.events/load-events path))` does the same job
  against `events.edn`, which is the durable copy `:events/recent` duplicates.
- [x] Cap `pa.state.db/trace-log` — the identical unbounded-`conj` shape,
  written by the tracing and effect-tracing interceptors on every single event.
- [x] Restore `:conversation` at startup and bound it in memory. `initial-db`
  starts it empty and dispatcher init replays only history, identity and
  settings — correct while a process *is* a session, silently amnesiac once
  clients come and go against a core that occasionally restarts. Phase 10
  narrows what "restore" means: replay the *active* session's log rather than
  one global one, and decide what a core restarting with no active session
  shows a client — the last saved session, or an empty conversation waiting on
  a first message. `pa.runtime.replay/replay` over
  `pa.storage.events/load-events` already reconstructs either; do that on start.
  The in-memory bound is a separate question from the wire-size one below — this
  is the collection that grows with ordinary use over a month-long process, and
  the durable copy on disk is exactly what makes dropping the head safe.
  **Settled otherwise:** a restarted core starts empty, and the last session
  is saved and loads with `/load`. Its session bounds it, so it is not trimmed.
- [x] Audit the scheduler for session-start assumptions: `ig/init-key` fires
  overdue jobs on the premise that startup is rare. In a process that starts
  once a month, "catch-up on init" and the 24h/7d heartbeat cadence need to be
  re-read as long-running behavior, not startup behavior.
  **Found:** overdue repeating tasks fired once per missed interval, and one
  failing task ended the ticker. Both are fixed.
- [x] Audit the timbre file appender for rotation — a per-session log file
  becomes a per-month log file.
  **Found:** the file never rotated. It does now.

### Runtime state shape

- [x] Rename `:ui/notifications` → `:notifications/pending`
  (`pa.state.db/initial-db`, `pa.state.transitions/{add,clear,dismiss}-*`,
  `pa.state.queries/notifications`). These are reminders coming due
  (`pa.scheduler.handlers`) — facts about the world that belong on every
  attached UI, and dismissing one anywhere should dismiss it everywhere. The
  `:ui/` prefix misfiles global domain state as per-viewport state. Command
  usage errors (`pa.commands.handlers`, `:command/rejected`) share the bucket
  and stay there: with a single user, a stray warning flashing on a second
  screen costs nothing worth the extra key.
- [x] Rename `:ui/history` → `:history/entries` (`pa.state.db`,
  `pa.state.transitions/{set,append}-history`, `pa.runtime.handlers` duplicate
  check, `pa.ui.app` recall). This is the input recall buffer backed by
  `:storage/history`, not conversation content — `:history/entries` matches the
  vocabulary the entries (`:history/text`) and effect (`:history/append`)
  already use. Global is right here too: one user, one typing history.
- [x] Get `:app/quit-ready?` out of the broadcast db. It is the one key here
  that is genuinely per-connection rather than global, and `pa.ui.app`'s
  `:runtime/db-updated` branch quits the charm program the moment a snapshot
  carries it — so with two clients attached, one quitting tears the other down
  with it. The renames above move keys that are correctly global; this one stops
  being shared state at all and becomes the reply to a `:session/extract` op,
  with core-side idempotency kept as a private guard the clients never see.
- [x] Add a monotonic `:db/rev` counter, incremented in the `:db` effect
  (`pa.runtime.executor`). This is what lets a client say "I'm at rev N" on
  reconnect and what makes introducing structural diffs later a non-event
  rather than a protocol break.
- [x] Implement `project-for-client` — the db minus what no UI reads
  (`:events/recent`, `:tool/results`; `trace-log` is a separate atom and was
  never in a snapshot to begin with). Snapshots are cheap in-process
  thanks to structural sharing; over a socket every unread key is re-serialized
  on every transition. Projection is where that cost is paid once, server-side.
- [x] Decide the growth policy for `:conversation` on the wire: a long session
  eventually makes every snapshot large regardless of projection. Either window
  it (client requests a range via an op) or accept full sends until measured
  otherwise — but decide it deliberately rather than discovering it. Phase 10
  helps here without settling it: a session is a bounded unit that ends and is
  replaced, so the runaway case is a single very long session rather than a
  month of accumulated conversation.
  **Decided:** every turn is sent, with tool output cut to a preview.
- [x] Add `:session/current` to the projected snapshot, and push a state update
  on `/load` — switching sessions replaces the conversation wholesale, and every
  attached client has to follow rather than keep rendering the old one.

### Fan-out

The in-process UI reaches core state through two pieces of global JVM state:
`tap>`/`add-tap` (`pa.runtime.interceptors/db-tap-interceptor` →
`pa.ui.subscribe/make-tap-sink`) and `log/merge-config!` installing a panel
appender (`pa.ui.core`). Both are fine for exactly one consumer and wrong for
N: each connection would re-register and fight the others.

- [x] Replace the `tap>` state broadcast with an `async/mult` owned by a core
  component; each connection taps it with its own `sliding-buffer 1`. Keep the
  `tap>` emission alongside it — Portal (`pa.observability`) is a legitimate
  second consumer and shouldn't lose the feed.
- [x] Give the log stream one appender installed once at core startup, feeding
  a mult; connections tap it with their own dropping buffers instead of each
  calling `merge-config!`.
- [x] `:ui/deltas` (`resources/system.edn`) becomes a mult on the same pattern —
  it's already a shared channel between dispatcher and UI, so it only needs
  fan-out, not restructuring.
- [x] Resolve `logging/set-console!`: `pa.core/-main` and `pa.ui.core` both
  silence stdout because the TUI owns the terminal. A core process with no
  attached UI has no such constraint and should log to stdout normally; that
  decision moves into the client.

### Wire protocol

Four message kinds over one connection:

```clojure
;; client → core
{:msg/kind :event :event/type :user/message :content "hi"}
{:msg/kind :op    :op/id 42 :op/type :session/hello :db/rev nil}

;; core → client
{:msg/kind :state  :db/rev 118 :db/value {...}}   ; projected snapshot
{:msg/kind :stream :stream/id :llm/delta :delta "…"}
{:msg/kind :reply  :op/id 42 :op/status :ok :value {...}}
```

- [x] `pa.protocol` — envelope construction, validation (clojure.spec, matching
  `pa.runtime.events`' existing `make-event`/`validate!` shape), and the
  allowlist of client-originable event types. A client must not be able to
  inject arbitrary internal events. Four originate in the UI today, and only
  three cross the wire: `:user/message`, `:command/*`, and
  `:notifications/clear`. `:app/quit-requested` does not — it means "end this
  process", which is no longer a thing a client gets to say (see Detach vs.
  shutdown). This namespace lives in core and depends on no transport.
- [x] Ops: `:session/hello` (returns identity, settings, command list, active
  LLM model name, and the current snapshot + rev), `:commands/list`,
  `:history/page`, `:mcp/resources`, and `:session/extract` (below).
- [x] Serve what the TUI reads straight off core components today.
  `pa.ui.core`'s init pulls `(mcp/all-resources mcp)` for @-mention completion
  and `(:model llm)` for the header, so `:pa.ui/terminal`'s `:mcp` and `:llm`
  refs both have to go. The model name rides along on `:session/hello`; the
  resource list gets its own op *and* a push, because MCP servers reconnect and
  restart mid-session and a one-shot hello payload would quietly go stale.
- [x] Make extraction a `:session/extract` op. There are two triggers today and
  neither survives the split intact: ctrl+c dispatches `:app/quit-requested`,
  whose handler runs `:extraction/run` with `:quit? true` and flips
  `:app/quit-ready?` for the UI to observe; and `ig/halt-key!` on the dispatcher
  falls back to a `:done` promise with a silent 120s block. The flag broadcasts
  to every client and the promise doesn't cross a socket. As an op with an
  `:op/id`, whoever asked gets a completion — or an observable timeout it can
  actually render — and nobody else is affected. Keep the double-run guard
  core-side so concurrent asks stay idempotent, and see Detach vs. shutdown for
  who calls it and when.
  **Dropped:** closing a session extracts it.
- [x] Move slash-command parsing server-side. `pa.ui.app` currently calls
  `command-event` and constructs `:command/rejected` itself
  (`pa.commands.parse` + `pa.commands.registry`), so every new UI would
  reimplement it. Clients send raw text; the core parses and answers with an
  event. Autocomplete is served by the `:commands/list` op instead of a shared
  registry.
- [x] Reconnect and resync: a client presents its last `:db/rev` on
  `:session/hello`; the core replies with a full projected snapshot (diffing is
  a later optimization, and `:db/rev` is what keeps that option open).
  Streams (`:llm/delta`, logs) are explicitly lossy across a reconnect — the
  authoritative text is accumulated by the `:llm/invoke` effect and reaches the
  client in the next state snapshot regardless.
- [x] Optimistic-echo rule: a client's own `:user/message` comes back in the
  broadcast snapshot, so clients either don't render optimistically or dedupe
  on `:event/id`. Document it in the protocol namespace — it's the kind of
  thing each new client would otherwise rediscover as a duplicate-message bug.

### Transport & daemon lifecycle

- [x] WebSocket server as an Integrant component, bound to loopback, one
  transit-encoded message per frame. WebSocket rather than a Unix socket
  because it serves both a local desktop client and (later, over the network) a
  phone, without running two transports. Needs a server dependency —
  `hato` is client-only today; http-kit is the light option.
- [x] Shared secret in `<PA_HOME>/config.edn` via the existing `#setting` aero
  plumbing (same pattern as `:llm` and `:mcp`), checked at connect. Loopback +
  shared secret is the local story; TLS and real tokens are the price of
  leaving the machine and stay out of this phase.
- [x] `pa.daemon` entry point + `daemon-config`: the full Integrant graph minus
  `:pa.ui/terminal` and `:ui/deltas`' UI half, plus the socket server. Single-
  instance lock under `<PA_HOME>` so two cores can't race on `events.edn` and
  the SQLite db — the same `daemon.edn` clients discover it through (see
  Process launch & lifecycle), not a second pidfile alongside it.
- [x] Verify SQLite WAL (enabled in Phase 6) and the `events.edn` write lock
  (`pa.storage.events` locks in-process only) actually hold when a REPL and the
  daemon are both live — the two-process case Phase 6 anticipated but never
  exercised. Phase 10's per-session logs shrink but do not remove the exposure:
  two processes usually write to different session directories, and collide
  exactly when both have the same session active.

### Process launch & lifecycle

The core's availability cannot depend on a client starting it. The TUI runs on
the same machine and can spawn a core; a phone or a web client cannot, and by
the time either exists the core has to be running already. So autostart is a
convenience that lives in the local app and that the core never assumes, and the
OS-managed path is the real answer rather than a nice-to-have.

- [x] `ada daemon` — run the core in the foreground, logging to stdout. This is
  the only true entry point: everything below either spawns exactly this command
  or connects to something that did, and nothing in `pa.daemon` may depend on
  who invoked it.
- [x] `ada` with no subcommand keeps meaning "attach the TUI", autostarting a
  core if none is running, so today's single-command UX survives the split.
  Sibling subcommands for what autostart can't cover: `ada status`, `ada stop`,
  `ada logs`.
- [x] Discovery via `<PA_HOME>/daemon.edn`, written at startup and removed on
  clean halt: `{:pid :port :started-at :version}`. The client checks pid
  liveness before trusting it (a `kill -9` leaves the file behind) and aborts on
  a version mismatch with an actionable message rather than a transit decode
  error. One file rather than a pidfile plus a port file, so the two can't skew.
  **As built:** the file stays after a halt. The operating system's lock on
  it says whether a core is running.
- [x] Discovery is local-only by construction — a remote client can't read the
  host's filesystem. Non-co-located clients get an explicit host/port/secret in
  their own config, and `daemon.edn` is the fallback the local client uses when
  nothing is configured. Writing both paths into one connect function now is
  what stops a second one appearing later.
- [x] Autostart race: two clients launching at once must not both spawn a core.
  The single-instance lock above has to be an atomic `CREATE_NEW`/`FileLock`,
  and the loser waits for the winner's `daemon.edn` instead of failing. Spawn
  detached, redirect to `<PA_HOME>/logs/daemon.log`, poll for a successful
  `:session/hello` on a bounded budget, and on timeout print the tail of that
  log — "connection refused" after a silently crashed core is a miserable first
  run.
- [x] No idle shutdown, ever. A core that exits when the last client detaches is
  invisible to the phone connecting at 9am for a reminder that came due
  overnight — the exact case this phase exists to serve. The core runs until it
  is told to stop.
- [ ] `ada install-agent`: a launchd LaunchAgent (`RunAtLoad` + `KeepAlive`)
  invoking `ada daemon`, logging to `<PA_HOME>/logs/daemon.log`. Optional while
  the TUI is the only client and autostart covers it; mandatory the moment a
  client exists that cannot spawn its own core. Note the interaction — `ada
  stop` against a `KeepAlive` job is restarted immediately, so it has to detect
  a managed core and say so rather than appearing to do nothing.
  **Open:** built, but never loaded into launchd.
- [x] Package the core as an uberjar, or at least a precomputed classpath.
  `bin/ada` is `cd <checkout> && exec clojure -M:run`; a `KeepAlive` job that
  re-resolves deps from a git checkout on every restart fails exactly when the
  checkout is mid-edit — which is when you least want the core down. It also
  forces the question of what a LaunchAgent points at: the installed artifact
  should not be the working tree.
- [x] A web client also needs its assets served from somewhere, and the
  transport is already http-kit — serving a bundle from the same port is nearly
  free and sidesteps origin questions. Out of scope to build, but the transport
  component must not assume a raw socket; WebSocket over a Unix socket is the
  choice that keeps this open.

### Detach vs. shutdown

Its own subsection because it is the one place the daemon changes user-visible
semantics rather than plumbing. Quitting a client currently ends the process,
and that exit is what triggers session extraction — by either of the two paths
described under Wire protocol.

Nothing scheduled writes to `:conversation`: reminders become notifications, and
task and reflection events touch runtime state or memory files. With no client
attached the active session therefore does not change, and scheduler events are
written to no session log. A proactive assistant turn — the scheduler starting a
conversation, or adding to one — would reopen this: it would need a session to
write to, and a rule for when that session ends.

- [x] `/quit` and `Ctrl-C` in a client mean *detach*: the connection closes and
  the core keeps running. Shutdown is `ada stop` (or `launchctl`) only.
- [x] Decide whether last-client-detach closes the active session or leaves it
  open for the next client to resume. Extraction needs no trigger of its own:
  Phase 10 made it part of closing a session, which `/load`, `/new` and quitting
  all do (`/save` does not — it is a checkpoint and writes no memories). What the
  daemon removes is one of those closes, the process exit, so a session nobody
  switches away from would stay open and unextracted until `ada stop`.
  If detach should close it, a reconnect within a few minutes should cancel that,
  so a dropped connection does not end a conversation. That grace period is about
  *when a session ends*, not a stand-in for a session boundary, and it changes
  nothing about what extraction reads.
  **Decided:** it closes the session, at once after quitting and 10
  minutes after a lost connection.
- [x] Decide when a session that was already saved, then continued, is extracted
  after a crash. Crash recovery extracts, names and saves unsaved sessions; a
  saved one is not an orphan, so turns added since its last close are extracted
  only the next time it is loaded and closed.
  **Decided:** at the next startup.
- [x] `ada stop` closes the active session and waits for sessions still closing in
  the background, as quitting does today.
- [x] Decide what `/load` and `/save` mean with two clients attached. Phase 10
  builds them single-client, where "swap the active session" is unambiguous;
  with N clients it is one client silently replacing everyone's conversation.
  Either that is accepted and broadcast loudly, or session switching becomes an
  op that requires the others to follow — but it stops being a local action the
  moment there is a second viewer.
  **Decided:** they apply to everyone. There is one session, whichever client
  is used.

### Module split

- [x] Restructure into `core/`, `ui-tui/`, and `app-tui/` with `tools.deps`
  `:local/root` — the low-ceremony option that keeps Calva, clj-kondo, and LSP
  working unchanged. Polylith is the plausible migration target once there are
  three real clients and its change-detection starts paying for itself; not
  before.
- [x] Split `resources/system.edn` into a core fragment plus a per-app overlay
  that adds the UI components, via aero `#include` or a merge in
  `pa.config/system-config`. Keep `runner.clj`'s test auto-discovery working
  across modules.
- [x] Convert the TUI to a protocol client: `pa.ui.subscribe`'s three
  `charm/cmd` watchers park on socket-fed channels instead of in-process ones,
  and `dispatch!` becomes a send. The charm `update-model` message types
  (`:runtime/db-updated`, `:llm/delta`, `:log/appended`) stay exactly as they
  are — that's the payoff for the seam already being in the right place.
- [x] Keep an in-process mode for development: the same client code against
  direct channels, no socket. The REPL workflow shouldn't require a running
  daemon.
- [x] Decide where `dev/` lands. `dev/user.clj`'s `set-prep!` builds the whole
  `config/system-config`, so after the split it either belongs to `app-tui` and
  keeps handing the REPL the fused graph, or splits so `core` carries its own
  daemon-only prep. That is the in-process question above seen from the other
  side — answer both at once, or the REPL and the app drift apart.
  **Decided:** it belongs to `app-tui`.

### Tests

- [x] Protocol round-trip: every client-originable event and every op survives
  transit encode/decode with keywords, namespaced keys, and `Instant` intact.
- [x] Rejection: an event type outside the client allowlist is refused, not
  dispatched.
- [x] Two-client fan-out: two fake connections both receive the state snapshot
  for a `:user/message` dispatched by one of them, and both see a reminder
  notification raised by the scheduler with no client involved.
- [x] Dismiss-everywhere: `:notification/dismiss` from one connection removes it
  from the other's next snapshot.
- [x] Backpressure: a connection that never drains drops its own frames and
  does not block the dispatcher — assert other connections keep receiving.
- [x] Reconnect: a client that drops and re-`hello`s gets a snapshot consistent
  with the current `:db/rev`; interleaved deltas missed while disconnected do
  not corrupt the rendered conversation.
- [x] Extraction op: two clients issuing `:session/extract` concurrently run it
  once and both get a reply; the guard holds and neither observes the other's
  run as state.
  **Dropped** with the op.
- [x] No cross-client teardown: one client detaching, or asking for extraction,
  leaves every other client's session untouched — the `:app/quit-ready?`
  regression, asserted directly.
- [x] Boundary: `core` compiles and its full test suite passes with
  `de.timokramer/charm.clj` absent from its `deps.edn`.
- [x] Stale `daemon.edn`: a file naming a dead pid is recovered from, not
  fatal — the client starts a fresh core and overwrites it.
- [x] Autostart race: two clients starting concurrently end up attached to one
  core, and the loser waits rather than erroring.
- [x] Detach is not shutdown: a client disconnect leaves the dispatcher and
  scheduler running, a reconnect inside the grace period cancels a pending session
  close, and a scheduler-raised notification survives having no clients.

---

## Phase 11b — Durable Reminders

Goal: No crash, restart or half-written file may lose a reminder, or keep the core from
starting. The core now runs unattended for weeks and launchd restarts it, so a fired reminder
nobody has seen yet must outlive the process that fired it.

Spec: [2026-12-28-durable-reminders](2026-12-28-durable-reminders/requirements.md).

- [x] Replace files in one step, through one shared function, wherever a file is rewritten: task
  files, session metadata and `memory.md`. They were emptied and then written (session
  metadata excepted), so a crash in between lost the content
- [x] Skip a task file that cannot be read, with a warning. One empty file used to keep the core
  from starting
- [x] Keep fired reminders in `<PA_HOME>/notifications/` until they are dismissed, and load them at
  startup
- [x] Mark a reminder's task completed only after its notification is on disk
- [x] Show when a reminder was due, since it may now be an old one

---

## Phase 11c — OS Notifications

Goal: A reminder that comes due is shown by macOS itself, whether or not a terminal is open. Phase
11 left delivery out: a reminder nobody is attached for is recorded, and seen at the next
connection.

Spec: [2026-12-28-os-notifications](2026-12-28-os-notifications/requirements.md).

A small Swift app, `Ada.app`, posts the notifications and reports clicks. The core starts it as a
child process and exchanges JSON lines with it, so every decision stays in the core. It is not a
client of `pa.protocol`: a client that is always connected would keep the session from ever closing.

- [x] Add `notifier-macos/`: the Swift source, its `Info.plist` and icon, and a script that builds
  and signs `Ada.app` without an Xcode project
- [x] Build and install the app into `<PA_HOME>/app/` with `ada install-agent`, and ask for
  permission there, while the person is present
- [x] Add a daemon-only component that starts the app, starts it again if it ends, and does nothing
  where there is no app
- [x] Post a notification when a reminder comes due, and not for those loaded at startup
- [x] Dismiss from the notification, and remove the notification when the reminder is dismissed in a
  client
- [x] Open the assistant when the notification is clicked
- [x] Snooze from the notification, which schedules the reminder again
- [x] Check what the trial on 2026-12-28 left open: the buttons, permission after a rebuild, and
  running under launchd

---

## Phase 12 — Skills

Goal: Teach the assistant a way of doing something by adding a folder, with no code. The format is
the open [Agent Skills](https://agentskills.io/specification) one, unchanged, so a skill written
for Claude Code can be used here and the other way round.

A skill is a folder with a `SKILL.md`: `name` and `description` in the front-matter, instructions
below it, and any files they refer to. The prompt always carries the names and descriptions. The
instructions are read when the model or the person asks for them.

- [ ] Load skills from `<PA_HOME>/skills/<name>/SKILL.md`: a `:skills/load` effect scans the folder
  and dispatches `:skills/loaded`. A skill that cannot be read, or has no description, is skipped
  with a warning, and never keeps the core from starting
- [ ] Share the front-matter parser, now private to `pa.storage.identity`
- [ ] List skills in the system message, before the memories, which change with every message. With
  no skills there is no section
- [ ] Add a `skill/read` tool that takes a skill's name and optionally one of its files. It cannot
  read outside that skill's folder. `fs/read-file` will not do, because the folder is not in the
  allowlist, and staying out of it is what keeps the assistant from rewriting its own skills
- [ ] Make each skill a slash command, `/<name> [text]`. The event that is stored holds the
  instructions, so that replay does not need the skill to be installed still
- [ ] Never let a skill replace a command that exists: `reg-command` overwrites without a word
- [ ] Keep the instructions out of what clients are sent (`pa.state.projection`), and out of
  `:attachments`, which the model is told never to take instructions from
- [ ] Add `/skills`, which scans the folder again and lists what is installed
- [ ] Write tests: a malformed skill, a path that leads out of the folder, a name that is taken, and
  replay of a session whose skill is gone

Out of scope: running a skill's scripts, which is Phase 12d. Claude Code's own additions to the
format (`context: fork`, inline shell commands, hooks) are left out too, and so is enforcing
`allowed-tools`.

Also out of scope: telling a connected client about a new skill. The command list is sent once, with
the hello, so after `/skills` the new skill runs, but it is offered while typing only once the client
is restarted.

---

## Phase 12b — Sharing Skills

Goal: One command adds a skill somebody else wrote, and sharing one takes no more than pushing its
folder to git. There is no registry and no package format.

    ada skill add owner/repo[/path]     # or a git URL, or a local folder
    ada skill list
    ada skill update [name]
    ada skill remove <name>

- [ ] `ada skill add`: fetch into a temporary folder, check it by the rules Phase 12 loads by, show
  the description and the files, ask, and only then copy it into `<PA_HOME>/skills/`. A skill is
  text the model obeys, so nothing is installed unseen
- [ ] Let the person choose when a repository holds several skills
- [ ] Refuse to replace a skill that is already installed; that is what `update` is for
- [ ] Warn when a skill has scripts, which will not be run until Phase 12d
- [ ] Record where a skill came from and at which commit, outside its `SKILL.md`
- [ ] `ada skill update`: show what changed before replacing anything, and say so when the installed
  copy was edited by hand
- [ ] `ada skill list` and `ada skill remove`
- [ ] Document writing, sharing and adding a skill in the README
- [ ] Write tests against a local git repository, without the network

---

## Phase 12c — Tools off the Loop, Approvals and Folder Access

Goal: A tool may take minutes, or wait for the person to allow it, while the assistant goes on
answering its clients. Scripts need both, and so do tools there are already: `:tool/invoke` calls the
tool on the dispatcher's loop, so a slow page or MCP server stops everything until it answers. The
folders tools may use can be changed from a client, instead of in a file followed by a restart.

- [ ] Run tools in a `future`, dispatching the same `:tool/result`. The calls of one turn still run
  one after another
- [ ] Hold back what would break a turn that is waiting for a tool. A message sent meanwhile lands
  between the call and its result, which providers reject, and `/clear` removes the call its result
  belongs to. `/load` and `/new` are refused already
- [ ] Give every tool call a time limit, after which the model gets an error as its result
- [ ] Add `/stop`, which ends the running tool, or refuses the one waiting for approval, and lets the
  turn finish
- [ ] Let a tool's spec say that it needs approval. A handler then records the pending request in the
  db instead of returning `:tool/invoke`; the answer starts the tool, or gives the model a refusal as
  its result
- [ ] Show the request in clients: add it to the projection and a prompt to the TUI, with what will
  run and its arguments in full. The answers are once, always and no
- [ ] Accept the answer as an event of its own in `pa.protocol`, naming the request it answers, and
  raise the version: an older client would show a turn that never ends. The first answer counts when
  several clients are connected
- [ ] Refuse the request when the session is left unattended. A turn in flight keeps the session
  open, so a request nobody will answer would keep it open for good
- [ ] Add `/allow <path> [read|write]`, which adds a folder to the allowlist in `tools.md` and applies it
  at once; `/allow` alone lists what is allowed, and `/disallow <path>` takes a folder off. The list
  is now edited by hand and read once, when the core starts. `write` gives both, since it does not
  imply `read` in the file, and is what is meant without either. A `deny` in the file still wins
- [ ] Refuse to allow `/`, the home folder, or anything that holds or is inside `<PA_HOME>`: the
  assistant could then change its own instructions, or this list
- [ ] Accept folders with spaces in their names, which the allowlist cannot express
- [ ] When a tool is refused a folder, ask the person instead: once, always (the same as `/allow`) or
  no. The model can cause the question but never answer it, and has no tool that changes the list
- [ ] Tell the model which folders it may use. It learns this today only by being refused
- [ ] Write tests: each answer, a late or second answer, a client leaving, a shutdown while a tool
  runs, and `/load` of a session that ended with a request pending

Out of scope: asking before tools that exist today, such as `fs/delete`. The means will be there; which
of them should ask is a separate decision.

---

## Phase 12d — Skills with Scripts

Goal: A skill can bring a script and have it run, without the script reaching anything the person did
not allow. Approval is not enough by itself, since nobody reads a script closely each time, and a
sandbox is not either, since what it lets through can be misused. So there are both.

**Not a shell.** The tool is `skill/run`: a skill, one of the files in its `scripts/`, and a list of
arguments. The model cannot compose a command line, so what was approved is what runs.

**The sandbox is macOS's own**, `/usr/bin/sandbox-exec` with a profile written by the core. A trial on
2026-12-30 (macOS 15.1) blocked writes outside one folder, reads of the home folder and the network,
in child processes too. Apple marks the command deprecated, but Claude Code relies on it as well.
Anthropic's [sandbox-runtime](https://github.com/anthropics/sandbox-runtime) wraps the same command and
adds a list of allowed domains; it is not used because it needs Node, is a beta, and lets everything be
read by default.

- [ ] Add `skill/run`, which needs approval (Phase 12c) and starts the script from the skill's folder,
  as the [format expects](https://agentskills.io/skill-creation/using-scripts). It cannot name a file
  outside `scripts/`
- [ ] Write the sandbox profile from the allowlist, so that a script reaches the same folders as the
  `fs` tools and there is one list to look after. Added to it: reading the system, the interpreter
  and the skill's folder, and a temporary folder made for the run. The rest of the home folder cannot
  be read, and that includes `<PA_HOME>` outside the workspace, with its keys, sessions and memories
- [ ] Do not run anything where there is no sandbox. Never fall back to running without one
- [ ] Give the script an environment of its own: `PATH`, `HOME`, a temporary folder and little else. A
  child inherits the core's by default, API keys included, and the sandbox does not hide it
- [ ] Keep the network off unless the person allows it for that skill, and say so in the request. It
  is all or nothing: allowing single domains takes a proxy. A script with the network can send away
  whatever it can read, so the request lists the allowed folders too
- [ ] Remember "always" for a script by a hash of the whole skill folder, so that any change to it,
  through `ada skill update` or by hand, asks again. Keep these answers where no tool can write
- [ ] Choose the interpreter from the file: its `#!` line or its extension, for `sh`, Python and Node.
  Name the missing one in the error. Many are installed in the home folder (nvm, uv), which the
  profile has to let be read
- [ ] Support Python scripts that declare their dependencies, through `uv run`. It downloads them, so
  it needs the network allowed, and a cache under `<PA_HOME>` because its own is not writable
- [ ] End the whole process tree at the time limit, on `/stop` and at shutdown. Destroying only the
  process leaves its children running (seen in a trial)
- [ ] Close the script's input, so that one that asks a question fails instead of waiting. Return its
  exit code, output and errors, cut to a limit that says how much is missing
- [ ] Replace the warning about scripts in `ada skill add`: list them, and say each asks before it
  first runs
- [ ] Write tests against the real sandbox, on macOS: a script that reads the home folder, writes
  outside, opens a connection, prints the environment, never ends, or prints without end

Out of scope: commands written into a skill's instructions, such as `git` steps, which are Phase 12e;
Linux, which has a different sandbox (bubblewrap); running scripts from scheduled tasks,
where nobody is there to approve; and allowing single domains.

---

## Phase 12e — Shell Commands

Goal: Follow a skill whose instructions say to run a command, as most of those written for coding
agents do. The measure is this repository's own `feature-spec` skill: started from Ada, it reads the
roadmap, creates the branch, asks its questions and writes the spec.

This is `shell/run`: a command line the model wrote, where Phase 12d runs only files that came with a
skill. It needs both of the phases before it, approval (12c) and the sandbox (12d).

**A command needs a place to run.** The core is a daemon and has no current folder, so each command
names one, which has to be allowed for writing (`/allow`, Phase 12c). There is no separate notion of a
project: a second list of folders would only have to agree with the first.

**The sandbox is the boundary, not the approval.** Matching the text of a command is easy to get
around: Claude Code's documentation calls [rules on arguments
fragile](https://code.claude.com/docs/en/permissions) and points to sandboxing. So a remembered
answer only saves a question, and never widens what a command can reach.

- [ ] Add `shell/run`: a command for `bash` and the folder to run it in, with Phase 12d's sandbox,
  environment, limits and process handling. A folder that is not allowed leads to the same question
  as with any other tool
- [ ] Let the sandbox read git's own settings in the home folder (`~/.gitconfig`, `~/.config/git`
  and the file `core.excludesFile` names): without the first, git does nothing at all
- [ ] Keep `.git/hooks` and `.git/config` read-only in every allowed folder, for the `fs` tools too.
  What is planted there runs later, outside the sandbox, when the person uses git. In a trial on
  2026-12-30 a hook could be written until this was denied, and `git checkout -b` still worked
  after. Work out the same for a worktree, whose `.git` is a file, and for `core.hooksPath`
- [ ] Ask before every command, showing all of it and the folder. "Always" covers the program and its
  subcommand (`git checkout`) in that folder, and only a plain command: one with `;`, `&&`, a pipe,
  a redirection or a substitution asks each time
- [ ] Let a command run outside the sandbox when it cannot work inside, such as `git push` and `gh`,
  which need the network and the person's credentials. The model has to request it, the question says
  so plainly, and the answer is only ever once or no
- [ ] Tell the model, along with a skill's instructions, which of its tools stand for the ones that
  skills name: `Bash`, `Read`, `Write`, and `AskUserQuestion`, for which it asks in its reply and
  waits
- [ ] Write tests: a hook or a setting planted through either tool, a write outside the
  allowed folders, a compound command after "always", and a request to leave the sandbox
- [ ] Run `feature-spec` from start to finish in a copy of this repository

Out of scope: undoing what a command did, since the sandbox does not stop `git checkout .` from throwing
away uncommitted work in an allowed folder; loading skills from a project's own `.claude/skills`, which
would let any cloned repository give instructions (`ada skill add <folder>` does it on purpose);
interactive commands; background processes such as a development server; and a multiple-choice
question tool.

---

## Phase 13 — Personality & Long-Term Evolution

Goal: Evolve the assistant into a durable long-term system.

> **Note (reviewed against current state):** several original items in this
> phase are already done elsewhere and have been dropped — `identity.md`
> already carries a personality schema (`name`, `traits`,
> `communication-style`, `values` front-matter) and `pa.llm.prompt/assemble`
> already injects it as a stable system-message prefix; memory decay scoring
> shipped in Phase 5 (`pa.db.memory/retrieve`).
>
> **Reflections folded into summarization, on demand instead of always-injected:**
> the Phase 6 `periodic-reflection` job (24h heartbeat, LLM digest of the last
> 7 days of daily notes → `cognition/reflections/`) turned out to be
> write-only — nothing ever reads those files back — and it duplicates the
> summarization pipeline below (both are "compress a pile of daily notes with
> an LLM"). Rather than wire it up as a second always-on job competing for
> system-prompt token budget, it's retired in favor of one summarization
> mechanism plus an on-demand `/reflect` command — the same command Phase 7
> speced as an illustrative example (`:cognition/reflect`) but never actually
> built.

- [ ] Add a `/rebuild-memory-index` slash command (Phase 7 command framework) → `:memory/rebuild-index` event → calls `(:rebuild! indexer)`. The rebuild logic already exists (`pa.memory.indexer/rebuild-memory-index!`, exposed as `:rebuild!` on the `:memory/indexer` component) but is only reachable from the REPL; this just wires a user-facing admin/recovery command through the existing registry/parse/dispatch machinery.
- [ ] Implement user model evolution: update `user.md` when new facts are extracted (distinct from the Phase 6 `memory.md` wisdom writer — `user.md` is the curated profile document, not the permanent-facts bullet list)
- [ ] Retire the standalone Phase 6 `periodic-reflection` job: remove the `:scheduler/periodic-reflection` heartbeat task, the `:reflection/run` effect, and `run-reflection!` (`pa.scheduler.effects`), along with the `cognition/reflections/` writes. Its LLM-digest behavior is superseded by the summarization pipeline + `/reflect` command below.
- [ ] Implement summarization pipeline: an LLM summarization pass over episodic daily memories, callable both (a) on a configurable age threshold as a background job, and (b) on demand over an explicit window — write distilled summaries as new semantic memory entries in `memory/semantic/` (directory exists per the Phase 2 layout but nothing writes to it yet)
- [ ] Implement `memory.md` promotion step in the consolidation job: after summarization, identify key insights worth permanent storage and merge them into `memory.md` via the wisdom writer from Phase 6; this is the bulk/background path complementing the per-session extraction path
- [ ] Implement the `/reflect [topic]` slash command speced in Phase 7 but never built: dispatches `:cognition/reflect`, runs the summarization pipeline on demand over a recent window (default last 7 days, or scoped to `topic` if given), and returns the digest as an assistant turn in the conversation — surfaced only when asked, never always-injected into system context
- [ ] Write tests for user model evolution: assert `user.md` updates correctly from extracted facts
- [ ] Write tests for summarization pipeline with fixture episodic memory sets, covering both the age-threshold and on-demand-window entry points
- [ ] Write test for `/reflect`: dispatching `:cognition/reflect` over fixture daily notes produces a digest that appears as a conversation turn (not injected into the system message)
