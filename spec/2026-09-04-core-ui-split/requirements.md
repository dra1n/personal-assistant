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
  session-scoped process and a leak in one that runs for a month. A restarted
  core starts empty and `:conversation` is bounded by its session, not trimmed (decisions 4 and
  5). Audit the scheduler's `ig/init-key` catch-up and 24h/7d heartbeat
  cadence for session-start assumptions, and the Timbre file appender for rotation.
- **Runtime state shape** — rename `:ui/notifications` → `:notifications/pending` and
  `:ui/history` → `:history/entries` (`pa.state.db`, `pa.state.transitions`,
  `pa.state.queries`, `pa.runtime.handlers`, `pa.ui.app`, `pa.ui.view`, and their tests).
  Keep `:app/quit-ready?` out of what clients receive, and remove it in Group 7. Add a monotonic `:db/rev`
  incremented in the `:db` effect (`pa.runtime.executor`). Implement `project-for-client`,
  including Phase 10's `:session/current` so every client renders which session it is
  looking at, and a state push on `/load` so a session switch is not silently local.
- **Fan-out** — replace the single-consumer `tap>` state broadcast
  (`pa.runtime.interceptors/db-tap-interceptor` → `pa.ui.subscribe/make-tap-sink`) and the
  single `log/merge-config!` panel appender (`pa.ui.core`) with core-owned `async/mult`s;
  `:ui/deltas` becomes a mult on the same pattern. Resolve `logging/set-console!` ownership.
- **Wire protocol** — a new `pa.protocol` namespace in `protocol/`: envelope construction, spec
  validation, and an allowlist of client-originable event types. Four message kinds
  (`:event`, `:op` client→core; `:state`, `:stream`, `:reply` core→client). Ops:
  `:client/hello`, `:client/bye`.
  Server-side slash-command parsing, with one client event carrying the raw submitted text.
  Reconnect/resync by saying hello again. A documented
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
  `launchctl` only. Phase 10 already closes a session — extract, name, save — on `/load`,
  `/new`, exit and crash recovery; the last client leaving becomes another such close (decision
  3), and this phase makes `ada stop` wait for closes in progress.
- **Module split** — `protocol/`, `core/`, `ui-tui/`, `app-tui/` via `tools.deps` `:local/root`;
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
   from one client replaces the conversation every other client is rendering. That is
   the point of a single session (decisions 1 and 2 below), and the state push carries it.
3. **Events in, state out; ops for everything else.** Pure event/state does not cover the
   initial snapshot, the command list, or saying goodbye.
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
   with two clients attached, one quitting tears the other down. Quitting
   a client becomes a detach, so nothing replaces it (decision 8).
10. **Slash-command parsing is server-side.** `pa.ui.app` currently calls `command-event` and
   constructs `:command/rejected` itself (`pa.commands.parse` + `pa.commands.registry`), so
   every new UI would reimplement it. Clients send raw text; the core answers with an event.
   Autocomplete uses the command list in the `:client/hello` reply instead of a shared registry.
11. **Streams are lossy across a reconnect; state is not.** `:llm/delta` and log frames may be
    missed while disconnected. The authoritative assistant text is accumulated by the
    `:llm/invoke` effect and reaches the client in the next state snapshot regardless.
12. **http-kit for the server.** `hato` is client-only today. WebSocket rather than a Unix
    socket, because one transport serves both a local desktop client and (later, over the
    network) a phone.
13. **One discovery file, not two.** `<PA_HOME>/daemon.edn` carries `{:pid :port :started-at
    :protocol-version :secret}`, readable by its owner only, and doubles as the single-instance lock, so a pidfile and a port file cannot
    skew. Local clients fall back to it; non-co-located clients get explicit host/port/secret
    in their own config, and both paths go through one connect function now so a second one
    does not appear later.

## Decisions settled in Group 1

Settled with the user on 2026-12-25, before any code depended on them.

1. **One daemon, one session, whichever client you use.** This is a feature, not a limitation
   to work around. Clients that connect while a session is active join it. If none is active
   they all see an empty conversation, and the first message from any of them starts the
   session; the dispatcher handles events one at a time, so simultaneous first messages cannot
   start two.
2. **`/load`, `/new`, `/clear` and `/save` apply to everyone**, through the ordinary state
   push. No special op. Switching mid-turn is already refused, whichever client asks.
3. **The last client leaving closes the session.** Launching a client afterwards starts a new
   one, as today.
   - *Quitting* (`Ctrl-C`, `/quit`) the last client closes it at once.
   - *Losing the connection* of the last client (sleep, network, a phone in the background)
     closes it after 10 minutes, unless a client connects first.
   - Either way the close waits for a reply in progress, because switching is refused mid-turn.
   - While another client is attached, nothing closes.

   The core has to tell the two apart, so quitting sends an explicit goodbye
   (`:client/bye`) before the socket closes.
4. **A restarted core starts empty.** The session that was open is saved and `/load` brings it
   back. This keeps Phase 10 design decision 6.
5. **`:conversation` is not trimmed in memory.** The prompt is built from it, so trimming would
   make the model forget in order to save memory that is not short: the largest saved session
   is 444 KB. The session is the bound. A model's context window is a separate problem, and
   not this phase's.
6. **On the wire, every turn is sent, without what no client draws.** Tool output is cut to a
   preview and attachment contents are left out (their name, type and error stay). In that
   444 KB session 400 KB is tool output, of which the TUI draws three lines per result. No
   windowing until something measured asks for it.
7. **Input history is capped at 50 entries in memory**, the number already loaded at startup,
   and is sent whole. `:history/page` is dropped: nothing would call it.
8. **`:session/extract` is dropped, and `:session/hello` is `:client/hello`.** Closing a session
   extracts it, and only `ada stop` waits for that. `:app/quit-ready?` stays until the TUI is a
   client (Group 7), because the in-process TUI quits on it; until then it is simply not
   projected.
9. **Client and core share a small module, `protocol/`**: `pa.protocol`, `pa.state.queries` and
   the pure part of command-line parsing. It depends on neither side and is written as `.cljc`,
   because web and mobile clients will most likely be ClojureScript. `ui-tui` depending on
   `core/` would put SQLite on every client's classpath.
10. **The module split comes right after Group 1, not last.** Separate repositories are the
    likely destination, with web and mobile clients beside the TUI, so the boundary is enforced
    from the start. One repository for now: nearly every group changes the protocol. For the
    same reason clients check a **protocol version**, not the app's version; separate repos
    release at different times. Wire encoding sits behind one function, so another format could
    be added without touching the rest.
11. **`dev/` belongs to `app-tui`**, which runs the combined graph in-process. **It takes the
    same single-instance lock as the daemon**, so a REPL beside a running daemon needs its own
    `PA_HOME`. Once the recovery guard is deleted, a REPL without the lock would treat the
    daemon's open session as a crashed one and rename its directory.
12. **Recovery also closes saved sessions that were continued before a crash**: those whose
    `:session/ended-at` is missing or older than the last event in their log. Closing skips
    turns already extracted, so a false match costs a log read. A sidecar without
    `:session/extracted-turns` predates the marker and is left alone, as `/load` treats it as
    fully extracted.

## Findings from the Phase 10 code

Checked against `main` at b0764ae, after Phase 10 merged. Each one contradicts or completes
something this spec assumed when it was written.

- **The db can hold promises.** `:app/exits-waiting` keeps whole shutdown events, including
  their `:done` promise, which transit cannot encode. `project-for-client` should therefore
  list the keys clients get rather than the ones they do not, so a key added later is private
  until someone decides otherwise. What the TUI reads today: `:conversation`,
  `:session/current`, `:sessions/saved` (the `/load` picker), `:identity`, `:settings`,
  notifications and history.
- **`:command/*` is not an allowlist.** Slash commands produce `:memory/note`,
  `:settings/set`, `:conversation/clear` and `:session/{save,load,list,new}-requested`; only
  `/help` produces a `:command/*` event. With parsing on the server, clients should not send
  any of these. They send one raw-text event, and the core decides whether it is a command or
  a `:user/message`.
- **The command list must be data.** Registry entries carry a `:->event` function. The
  selector and the argument hints also need each command's `:arg-spec`.
- **`:notification/dismiss` has a handler but nothing in the UI sends it**; `^X` sends
  `:notifications/clear`. The dismiss tests need it on the allowlist too.
- **There is no `/quit` command.** Quitting is `Ctrl-C` only, so `/quit` has to be added, and
  handled in the client, since it no longer means anything to the core.
- **The recovery guard misfires under `KeepAlive`.** Recovery skips a session written to in the
  last five minutes, in case another process still has it open. launchd restarts a crashed core
  within seconds, so the session that just crashed is always skipped, and waits for the *next*
  restart, perhaps weeks later. The single-instance lock replaces the guard; delete
  `recency-guard-ms` in `pa.session.recovery` when it lands.
- **launchd may kill the core mid-shutdown.** Stopping extracts and names the open session and
  waits up to 120 s. launchd sends SIGKILL after `ExitTimeOut`, so the LaunchAgent has to set
  it higher than that.
- **`pa.runtime.dispatcher/ig/halt-key!` reads `:app/quit-ready?`** to avoid extracting twice.
  Removing the key from the db needs a replacement for that check.
- **Trimming `:conversation` changes what the model sees.** The prompt is built from it
  (`pa.llm.prompt`). Extraction and naming are safe, because they read the session's log.
- **Overdue repeating tasks fire once per missed interval.** `advance-task!` adds a single
  interval, so a daily task 30 days late fires 31 times, one per one-minute tick. This is the
  answer to half of the scheduler audit, and it also applies after a laptop sleeps.
- **The log file never rotates.** `pa.logging` uses a plain `spit-appender`. This is the answer
  to the logging audit.
- **Core requires the UI in one place.** `pa.system` requires `pa.ui.core`; `pa.core` also
  reads the `:pa.ui/terminal` component. Nothing else in core depends on the UI.
- **transit-clj and http-kit are already on the classpath**, but only through Portal. Both need
  to be declared in `core/deps.edn`.
- **An `:arg-spec` can hold functions**: `:current-fn` (`/markdown`) and `:options-fn` (`/load`),
  neither of which can be sent. `:options-fn` is never called. `:current-fn` can become the key
  of the setting it reads. MCP servers add commands as they connect, but they all do so before a
  client can, so the list needs no push.
- **Only the client that sent a message shows the reply streaming.** The TUI opens its live
  preview when Enter is pressed on something that is not a command, which neither a second
  client nor one that sends raw text can know. `:turn/in-flight?` goes in the projection and
  opens the preview instead.
- **`:tool/results` and `:memories` also grow forever**, the first with every full tool result.
  Nothing outside tests and the REPL reads either one.
- **`Instant` does not survive transit by default**, and session dates read from `session.edn`
  are `java.util.Date` while live ones are `Instant`. The protocol needs a handler for
  `Instant` and should settle on one type.

## Context

- **The seam already exists in the right place.** `pa.ui.subscribe` gives the UI exactly three
  charm message types — `:runtime/db-updated`, `:llm/delta`, `:log/appended` — and those stay
  exactly as they are after the split. That is the payoff for the contract already being
  narrow: the TUI's `update-model` does not change, only what its watchers park on.
- **Two pieces of global JVM state block fan-out.** `tap>`/`add-tap` and
  `log/merge-config!` are both fine for exactly one consumer and wrong for N — each
  connection would re-register and fight the others. Portal (`pa.observability`) stays a
  legitimate second `tap>` consumer and must not lose the feed.
- **Phase 10 (Session Management) has landed, and subtracts work from this phase.** Sessions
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
