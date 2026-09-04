# Requirements: Phase 11 — Core/UI Split (Daemon + Wire Protocol)

## Goal

Separate the cognitive core from the terminal UI so that several clients — the existing TUI
now, a desktop or mobile client later — attach over a wire protocol to one long-lived core
process holding a single conversation. The protocol is not new machinery: the UI's contract
with the core is already `dispatch!` in and three `core.async` streams out
(`pa.ui.subscribe`), and this phase serializes exactly that contract rather than inventing a
second execution path. The daemon also fixes Phase 6's scheduler, which today only fires
while the TUI happens to be running: with a core process, a reminder coming due at 3am is
recorded in runtime state and is there for whoever connects next. The deliverable is the
seam plus the TUI converted into a client of it — one real consumer proving the seam is
honest.

## Scope

### In scope

- **Process-lifetime hygiene** — cap `:events/recent` (`pa.runtime.dispatcher/process-event!`)
  and `pa.state.db/trace-log`, both unbounded `conj` sites that are harmless in a
  session-scoped process and a leak in one that runs for a month. Restore `:conversation` at
  startup by replaying the *active session's* `pa.storage.events/load-events` through
  `pa.runtime.replay/replay` — Phase 10 makes "which log" a real question — and bound it in
  memory. Audit the scheduler's `ig/init-key` catch-up and 24h/7d heartbeat
  cadence for session-start assumptions, and the Timbre file appender for rotation.
- **Runtime state shape** — rename `:ui/notifications` → `:notifications/pending` and
  `:ui/history` → `:history/entries` (`pa.state.db`, `pa.state.transitions`,
  `pa.state.queries`, `pa.runtime.handlers`, `pa.ui.app`, `pa.ui.view`, and their tests).
  Remove `:app/quit-ready?` from broadcast state entirely. Add a monotonic `:db/rev`
  incremented in the `:db` effect (`pa.runtime.executor`). Implement `project-for-client`,
  including Phase 10's `:session/current` so every client renders which session it is
  looking at, and a state push on `/load` so a session switch is not silently local.
- **Fan-out** — replace the single-consumer `tap>` state broadcast
  (`pa.runtime.interceptors/db-tap-interceptor` → `pa.ui.subscribe/make-tap-sink`) and the
  single `log/merge-config!` panel appender (`pa.ui.core`) with core-owned `async/mult`s;
  `:ui/deltas` becomes a mult on the same pattern. Resolve `logging/set-console!` ownership.
- **Wire protocol** — a new `pa.protocol` namespace in core: envelope construction, spec
  validation, and an allowlist of client-originable event types. Four message kinds
  (`:event`, `:op` client→core; `:state`, `:stream`, `:reply` core→client). Ops:
  `:session/hello`, `:commands/list`, `:history/page`, `:mcp/resources`, `:session/extract`.
  Server-side slash-command parsing. Reconnect/resync via `:db/rev`. A documented
  optimistic-echo rule.
- **Transport & daemon** — http-kit WebSocket server as an Integrant component bound to
  loopback, one transit-encoded message per frame; shared secret from `<PA_HOME>/config.edn`
  through the existing `#setting` aero plumbing; `pa.daemon` entry point with a
  `daemon-config` graph; single-instance lock under `<PA_HOME>`.
- **Process launch & lifecycle** — `ada daemon`, `ada status`, `ada stop`, `ada logs`;
  `ada` with no subcommand still means "attach the TUI", autostarting a core if none is
  running; discovery via `<PA_HOME>/daemon.edn` with pid-liveness and version checks;
  an atomic single-instance lock that makes the autostart race safe; `ada install-agent`
  writing a launchd LaunchAgent; uberjar (or precomputed classpath) packaging so a
  `KeepAlive` job does not re-resolve deps from a working tree on every restart.
- **Detach vs. shutdown** — `/quit` and `Ctrl-C` detach; shutdown is `ada stop` or
  `launchctl` only. Extraction moves to a `:session/extract` op, run on last-client-detach
  behind a debounce and forced on `ada stop`.
- **Module split** — `core/`, `ui-tui/`, `app-tui/` via `tools.deps` `:local/root`;
  `resources/system.edn` split into a core fragment plus a per-app overlay; TUI converted to
  a protocol client; an in-process mode preserved for REPL development.

### Out of scope

- **Multiple users or concurrent conversations.** `pa.state.db/db` stays a single global atom
  with no session keying. Connections are subscribers, not sessions.
- **Remote / off-machine access.** This phase binds to loopback with a shared secret. TLS and
  real tokens are a backlog item.
- **Non-Clojure clients.** The wire format is transit and assumes Clojure or ClojureScript on
  both ends. A native Swift/Kotlin client would need a string-keyed JSON envelope; that is an
  explicit non-goal, and reversing it later is a migration.
- **Building the desktop or mobile client.** The TUI is the one consumer that proves the seam.
- **Notification delivery.** A reminder coming due with nobody attached is *recorded*, not
  pushed. There is no OS notification and nothing in the tree to build one on. It surfaces
  when someone next connects.
- **Serving a web bundle.** The transport must not foreclose it, but no assets are served
  in this phase.
- **Structural state diffs.** `:db/rev` exists to keep that option open; snapshots stay full.
- **Session management itself.** Per-session event logs, `/load`, `/save`, and
  content-derived naming land in Phase 10 and are a prerequisite here, not part of this
  phase. What this phase owns is the multi-client consequence: what `/load` means when two
  clients are attached.
- **Polylith.** `tools.deps` `:local/root` is the low-ceremony option that keeps Calva,
  clj-kondo, and LSP working unchanged. Polylith is the plausible migration target once
  there are three real clients.

## Design decisions

1. **One user, one *active* conversation, one db.** No session keying in the db: Phase 10's
   sessions are a storage and lifecycle concept, and exactly one is active at a time, so a
   connection is still a subscriber to one global state rather than a session of its own.
   Concurrent `:user/message` from two clients is already serialized by the dispatcher's
   single go-loop, so turn ordering is correct for free.
2. **Session switching is global, and that is a decision rather than an accident.** `/load`
   from one client replaces the conversation every other client is rendering. Phase 10 builds
   it single-client, where this is unambiguous; here it is either accepted and broadcast
   loudly, or promoted from a local action into an op the other clients must follow.
3. **Events in, state out; ops for everything else.** Pure event/state does not cover the
   initial snapshot, history pagination, the command list, or extraction on the way out.
   Those are request/response and get an explicit correlated `:op/id` rather than being
   smuggled through the event stream.
4. **Transit on the wire.** The namespaced-keyword event maps that already flow through
   `dispatch!` cross the socket unchanged and `Instant` survives, so there is no translation
   layer. This is the decision that makes the split cheap, and the one that excludes native
   clients.
5. **Core never requires a UI namespace.** The forcing function is the dependency list, not
   discipline: `core/deps.edn` must not contain `de.timokramer/charm.clj`. If core compiles
   and its tests pass without it, the boundary is honest. This is a blocking merge criterion.
6. **Per-connection backpressure.** A slow or wedged client drops its own frames and must
   never stall the dispatcher go-loop every other client depends on — the same
   sliding/dropping buffer discipline `pa.ui.subscribe` already uses, applied per connection.
7. **The core's availability never depends on a client starting it.** `ada daemon` is the one
   true entry point; everything else spawns exactly that command or connects to something
   that did. Autostart is a convenience local clients get; a phone cannot spawn a process on
   the host, so the LaunchAgent is the real answer, not a nice-to-have.
8. **No idle shutdown, ever.** A core that exits when the last client detaches is invisible to
   the phone connecting at 9am for a reminder that came due overnight — the exact case this
   phase exists to serve. The core runs until told to stop.
9. **`:app/quit-ready?` stops being shared state.** The renames in Runtime state shape move
   keys that are correctly global; this one is genuinely per-connection. `pa.ui.app`'s
   `:runtime/db-updated` branch quits the charm program the moment a snapshot carries it, so
   with two clients attached, one quitting tears the other down. It becomes the reply to a
   `:session/extract` op, with core-side idempotency kept as a private guard clients never see.
10. **Slash-command parsing is server-side.** `pa.ui.app` currently calls `command-event` and
   constructs `:command/rejected` itself (`pa.commands.parse` + `pa.commands.registry`), so
   every new UI would reimplement it. Clients send raw text; the core answers with an event.
   Autocomplete is served by the `:commands/list` op instead of a shared registry.
11. **Streams are lossy across a reconnect; state is not.** `:llm/delta` and log frames may be
    missed while disconnected. The authoritative assistant text is accumulated by the
    `:llm/invoke` effect and reaches the client in the next state snapshot regardless.
12. **http-kit for the server.** `hato` is client-only today. WebSocket rather than a Unix
    socket, because one transport serves both a local desktop client and (later, over the
    network) a phone.
13. **One discovery file, not two.** `<PA_HOME>/daemon.edn` carries `{:pid :port :started-at
    :version}` and doubles as the single-instance lock, so a pidfile and a port file cannot
    skew. Local clients fall back to it; non-co-located clients get explicit host/port/secret
    in their own config, and both paths go through one connect function now so a second one
    does not appear later.

## Open decisions to settle in Group 1

These are listed in the roadmap as decisions rather than tasks. They are settled explicitly
and recorded here before the code that depends on them is written.

- **`:conversation` growth policy on the wire.** A long session eventually makes every
  snapshot large regardless of projection. Either window it (client requests a range via an
  op) or accept full sends until measured otherwise — but decide deliberately rather than
  discovering it.
- **Where `dev/` lands.** `dev/user.clj`'s `set-prep!` builds the whole
  `config/system-config`, so after the split it either belongs to `app-tui` and keeps handing
  the REPL the fused graph, or splits so `core` carries its own daemon-only prep. This is the
  in-process-mode question seen from the other side; answer both at once or the REPL and the
  app drift apart.
- **Whether last-client-detach should close the active session.** Phase 10 already answers
  the harder half of this — extraction is session-scoped and runs on `/save` and on session
  close, so the debounce window is no longer standing in for a missing session boundary. What
  is left is a policy call: does the last client leaving end the session, or does it stay open
  for the next client to resume? If it ends it, the close runs behind a debounce that a
  reconnect cancels, and `ada stop` forces it.
- **What `/load` and `/save` mean with two clients attached.** Phase 10 builds them
  single-client. With N clients, `/load` is one client replacing everyone's conversation —
  either broadcast loudly as a state push, or promoted into an op the others must follow.

## Context

- **The seam already exists in the right place.** `pa.ui.subscribe` gives the UI exactly three
  charm message types — `:runtime/db-updated`, `:llm/delta`, `:log/appended` — and those stay
  exactly as they are after the split. That is the payoff for the contract already being
  narrow: the TUI's `update-model` does not change, only what its watchers park on.
- **Two pieces of global JVM state block fan-out.** `tap>`/`add-tap` and
  `log/merge-config!` are both fine for exactly one consumer and wrong for N — each
  connection would re-register and fight the others. Portal (`pa.observability`) stays a
  legitimate second `tap>` consumer and must not lose the feed.
- **Phase 10 (Session Management) lands first, and subtracts work from this phase.** Sessions
  give extraction a real boundary instead of the debounce proxy this spec originally carried
  as an open question, and they bound `:conversation` growth by making a session a unit that
  ends rather than a month of accumulated history. They also add one obligation: `/load` and
  `/save` are built single-client in Phase 10, and this phase has to decide what they mean
  with a second viewer attached.
- **Per-session event logs shrink but do not remove the two-process exposure.** With one
  `events.edn`, a REPL and the daemon always contend; with per-session logs they contend
  exactly when both have the same session active — rarer, and therefore easier to miss.
- **This supersedes Phase 6's "migration path to a background daemon" sketch**, which is kept
  in the roadmap for the record.
- **Two live processes is a case Phase 6 anticipated but never exercised.** SQLite WAL and
  `pa.storage.events`' in-process-only write lock have to be verified with a REPL and the
  daemon both running — against Phase 10's per-session paths, which is where the lock now
  lives.
- **`bin/ada` is currently `cd <checkout> && exec clojure -M:run`.** A `KeepAlive` job
  pointing at that fails exactly when the checkout is mid-edit — which is when you least want
  the core down. Packaging forces the question of what a LaunchAgent points at, and the answer
  is not the working tree.
