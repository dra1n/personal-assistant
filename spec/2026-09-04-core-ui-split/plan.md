# Plan: Phase 11 — Core/UI Split (Daemon + Wire Protocol)

Task groups are organized by deliverable rather than by roadmap heading — each group ends
somewhere testable, and roadmap bullets fold into whichever group ships them. Each group
folds in its own tests; a group is done only when it is tested.

## Before starting

Phase 10 is merged and this spec has been checked against its code; read "Findings from the
Phase 10 code" and "Decisions settled in Group 1" in `requirements.md` first. The architecture rules in the root `CLAUDE.md` apply throughout.

## Task groups

### Group 1 — Decisions & hygiene sweep

Settles the open questions before code depends on them, and fixes the unbounded-growth bugs
the daemon creates. None of this is protocol work — it is the category of bug that is cheaper
to sweep before the split than to debug through a socket afterwards.

- [x] Settle the open decisions, and record them in `requirements.md`
- [x] Cap `:events/recent` at a bounded tail (~500) in `pa.runtime.dispatcher/process-event!`
      — every event is conj'd forever today, carrying full payloads (LLM responses, tool
      results) because handlers pass the whole event to `:event/store`
- [x] Document the replay tradeoff at the cap site: in-memory `replay` over `:events/recent`
      currently spans the whole session; capped, a full replay goes to disk instead, which is
      already supported — `(replay initial-db (storage.events/load-events path))` does the
      same job against `events.edn`, the durable copy `:events/recent` duplicates
- [x] Cap `pa.state.db/trace-log` — the identical unbounded-`conj` shape, written by the
      tracing and effect-tracing interceptors on every single event
- [x] Cap `:tool/results`, `:memories` and `:ui/history` the same way. `:conversation` stays
      whole: its session bounds it
- [x] Restart: starting empty is what the code already does; assert it, and that the last
      session loads back in full
- [x] Recovery also closes saved sessions continued before a crash (decision 12)
- [x] Make an overdue repeating task fire once and move to its next future time, instead of
      firing once per missed interval (audit finding)
- [x] Finish the scheduler audit: the 24h/7d heartbeat cadence (`pa.scheduler.heartbeat`) as
      long-running behavior rather than startup behavior
- [x] Rotate the log file — `pa.logging`'s appender never does (audit finding)
- [x] Tests: `:events/recent` and `trace-log` stay bounded across N events; a long-overdue
      repeating task fires once; a restart behaves as decided

### Group 1b — Module skeleton

Moves the split forward from Group 7, so that everything after it is written on the right side
of the boundary. Behavior does not change.

- [x] Restructure into `protocol/`, `core/`, `ui-tui/` and `app-tui/` with `tools.deps`
      `:local/root`, which keeps Calva, clj-kondo and LSP working unchanged. `protocol` depends
      on no other module; `core` on `protocol`; `ui-tui` on `protocol` and, until Group 7, on
      `core`; `app-tui` on all three
- [x] Remove `de.timokramer/charm.clj` from `core/deps.edn`; `pa.system` stops requiring
      `pa.ui.core`. Core compiles and its full suite passes without it from here on
- [x] Move `pa.state.queries` and the pure part of `pa.commands.parse` to `protocol/` as
      `.cljc`. Parsing takes the known command names as an argument instead of reading the
      registry
- [x] Split `resources/system.edn` into a core fragment plus a per-app overlay that adds the UI
      components, via aero `#include` or a merge in `pa.config/system-config`
- [x] `dev/` moves to `app-tui` and keeps handing the REPL the combined graph
- [x] `runner.clj` auto-discovers tests in every module, and `bin/test` runs them all, each
      module on its own classpath
- [x] Update `CLAUDE.md` and the README for the new layout. `bin/ada` did not change: the root
      `deps.edn` still runs the app

### Group 2 — Runtime state shape & fan-out

Makes core state safe to broadcast to N consumers: keys named for what they are rather than
who reads them, a revision counter, a projection, and mults replacing the two pieces of
global JVM state that only ever supported one consumer.

- [x] Rename `:ui/notifications` → `:notifications/pending` across `pa.state.db/initial-db`,
      `pa.state.transitions/{add,clear,dismiss}-*`, `pa.state.queries/notifications`,
      `pa.ui.view`, and the affected tests. These are reminders coming due
      (`pa.scheduler.handlers`) — facts about the world that belong on every attached UI, and
      dismissing one anywhere should dismiss it everywhere
- [x] Leave command usage errors (`pa.commands.handlers`, `:command/rejected`) in the same
      bucket: with a single user, a stray warning flashing on a second screen costs nothing
      worth the extra key
- [x] Rename `:ui/history` → `:history/entries` across `pa.state.db`,
      `pa.state.transitions/{set,append}-history`, `pa.runtime.handlers`' duplicate check, and
      `pa.ui.app` recall — matching the vocabulary the entries (`:history/text`) and effect
      (`:history/append`) already use
- [x] Add a monotonic `:db/rev` counter incremented in the `:db` effect
      (`pa.runtime.executor`)
- [x] Include Phase 10's `:session/current` in the projection, and push a state update on
      `/load` — switching sessions replaces the conversation wholesale, and every attached
      client has to follow rather than keep rendering the old one
- [x] Implement `project-for-client` as a list of the keys clients get, not of the ones they
      do not: `:app/exits-waiting` can hold promises, which cannot be encoded, and
      `:events/recent`, `:tool/results` and `:sessions/closing` are of no use to a UI. Include
      `:sessions/saved`, which the `/load` picker reads, and `:turn/in-flight?`, which opens the
      live preview in every client. Cut tool output to a preview and drop attachment contents
      (decision 6). Snapshots
      are cheap in-process thanks to structural sharing; over a socket every unread key is
      re-serialized on every transition, and projection is where that cost is paid once
- [x] Replace the `tap>` state broadcast with an `async/mult` owned by a core component
      (`pa.runtime.interceptors/db-tap-interceptor`); each connection taps it with its own
      `sliding-buffer 1`. Keep the `tap>` emission alongside it — Portal (`pa.observability`)
      is a legitimate second consumer and must not lose the feed
- [x] Give the log stream one appender installed once at core startup feeding a mult;
      connections tap it with their own dropping buffers instead of each calling
      `merge-config!` (`pa.ui.core` today)
- [x] Convert `:ui/deltas` (`resources/system.edn`) to a mult on the same pattern — already a
      shared channel between dispatcher and UI, so it needs fan-out, not restructuring
- [x] Resolve `logging/set-console!`: `pa.core/-main` and `pa.ui.core` both silence stdout
      because the TUI owns the terminal. A core with no attached UI has no such constraint and
      should log to stdout normally; move that decision into the client
- [x] Tests: two taps on each mult both receive; `project-for-client` returns only listed keys;
      `:db/rev` advances once per `:db` effect

As built: `:pa.runtime/streams` owns all three broadcasts and makes each subscriber's channels
itself, so none of them can block the others. The state stream carries the db; whoever serves
clients projects it (`pa.state.projection`), once for all of them in Group 4. The TUI already
reads the projection, with `:app/quit-ready?` added for it alone. The projection also shortens
long tool-call arguments and reduces `:identity` to the names and the message of the day. The
largest saved session went from 444 KB to about a quarter of that per update. Nothing in core
silences the console any more: `pa.app-tui` and `pa.ui.core` do, and the TUI needs its own way
to once it no longer depends on core.

### Group 3 — `pa.protocol` and the op surface

The wire contract itself, as a core namespace that depends on no transport. Testable end to
end before a socket exists.

- [ ] `pa.protocol` — envelope construction and validation via `clojure.spec`, matching the
      existing `make-event` / `validate!` shape in `pa.runtime.events`. Four message kinds:
      `:event` and `:op` client→core, `:state` / `:stream` / `:reply` core→client
- [ ] Allowlist of client-originable event types: one raw-text event for everything typed
      (messages and commands alike), `:notifications/clear` and `:notification/dismiss`. Not
      `:command/*`: commands produce events of many types, and the core now makes them.
      `:app/quit-requested` is excluded — it means "end this process",
      which is no longer a thing a client gets to say
- [ ] Op `:client/hello` — returns the protocol version, identity, settings, command list, active LLM model name,
      and the current projected snapshot + `:db/rev`
- [ ] Op `:client/bye` — a client is quitting, as opposed to losing its connection
- [ ] Ops `:commands/list` and `:mcp/resources`, each also pushed when it changes.
      `:commands/list` returns data only: no `:->event`, and an `:arg-spec` without
      `:current-fn` and `:options-fn`
- [ ] Encode `Instant`, which transit does not handle by default, and settle on one date type;
      dates read back from `session.edn` are `java.util.Date`
- [ ] Serve off core components what the TUI reads directly today: `pa.ui.core`'s init pulls
      `(mcp/all-resources mcp)` for @-mention completion and `(:model llm)` for the header, so
      `:pa.ui/terminal`'s `:mcp` and `:llm` refs both go. The model name rides on
      `:client/hello`; the resource list gets its own op *and* a push, because MCP servers
      reconnect and restart mid-session and a one-shot hello payload would quietly go stale
- [ ] Move slash-command parsing server-side: clients send raw text, the core runs
      `pa.commands.parse` + `pa.commands.registry` and answers with an event.
      `pa.ui.app`'s `command-event` call and its hand-built `:command/rejected` go away
- [ ] Reconnect and resync: a client presents its last `:db/rev` on `:client/hello`; the core
      replies with a full projected snapshot. Streams are explicitly lossy across a reconnect
- [ ] Document the optimistic-echo rule in the protocol namespace: a client's own
      `:user/message` comes back in the broadcast snapshot, so clients either don't render
      optimistically or dedupe on `:event/id` — otherwise each new client rediscovers it as a
      duplicate-message bug
- [ ] Tests: protocol round-trip through transit for every client-originable event and every
      op, keywords / namespaced keys / `Instant` intact; a non-allowlisted event type refused
      rather than dispatched

### Group 4 — Transport & daemon process

- [ ] http-kit WebSocket server as an Integrant component bound to loopback, one
      transit-encoded message per frame. WebSocket rather than a Unix socket because one
      transport serves both a local desktop client and, later, a phone. Declare
      http-kit and transit-clj — both are on the classpath today only through Portal
- [ ] Per-connection backpressure: each connection gets its own sliding/dropping buffers and
      drops its own frames; a wedged client must never stall the dispatcher go-loop
- [ ] Shared secret in `<PA_HOME>/config.edn` via the existing `#setting` aero plumbing (same
      pattern as `:llm` and `:mcp`), checked at connect; add a commented block to
      `resources/templates/config.edn`
- [ ] `pa.daemon` entry point + `daemon-config`: the full Integrant graph minus
      `:pa.ui/terminal` and `:ui/deltas`' UI half, plus the socket server
- [ ] Single-instance lock under `<PA_HOME>` so two cores cannot race on `events.edn` and the
      SQLite db — the same `daemon.edn` clients discover the core through, not a second
      pidfile alongside it
- [ ] Delete the five-minute guard in `pa.session.recovery` once the lock holds. Under launchd
      it would skip exactly the session that just crashed, until the restart after next
- [ ] Verify that a second process on the same `PA_HOME`, a REPL included, is refused by the
      lock. `pa.storage.events` locks in-process only, so two live cores on one home are
      prevented rather than supported (decision 11)
- [ ] Tests: two fake connections both receive the snapshot for a `:user/message` dispatched
      by one of them; a connection that never drains drops its own frames while others keep
      receiving; `:notification/dismiss` from one connection clears it from the other's next
      snapshot

### Group 5 — Detach vs. shutdown

The one place the daemon changes user-visible semantics rather than plumbing.

- [ ] `/quit` and `Ctrl-C` in a client mean *detach*: the connection closes and the core keeps
      running. Shutdown is `ada stop` (or `launchctl`) only. `/quit` does not exist yet; add it
      in the client
- [ ] The last client leaving closes the active session, through the same path as `/new`
      (`:session/left`): at once after `:client/bye`, after 10 minutes when the connection was
      lost, unless a client connects first. A turn in flight holds the close until it ends.
      `ada stop` closes at once
- [ ] A core that is never connected to needs no path of its own: recovery closes a crashed
      session without a client, and nothing scheduled writes to `:conversation`. Assert it
- [ ] No idle shutdown, ever: assert the core survives the last detach
- [ ] Tests: a client disconnect leaves the dispatcher and scheduler running; a reconnect
      inside the grace period cancels the pending close; a scheduler-raised notification
      survives having no clients; quitting the last client closes the session at once, but not
      mid-turn; one client detaching leaves every other client's session untouched (the
      `:app/quit-ready?` regression, asserted directly)

### Group 6 — Process launch & lifecycle

- [ ] `ada daemon` — run the core in the foreground, logging to stdout. The only true entry
      point: everything else either spawns exactly this command or connects to something that
      did, and nothing in `pa.daemon` may depend on who invoked it
- [ ] `ada` with no subcommand keeps meaning "attach the TUI", autostarting a core if none is
      running, so today's single-command UX survives the split
- [ ] Sibling subcommands for what autostart cannot cover: `ada status`, `ada stop`, `ada logs`
- [ ] Discovery via `<PA_HOME>/daemon.edn` — `{:pid :port :started-at :protocol-version}`, written at
      startup and removed on clean halt. The client checks pid liveness before trusting it (a
      `kill -9` leaves the file behind) and aborts on a protocol version mismatch with an actionable
      message rather than a transit decode error
- [ ] One connect function covering both paths: `daemon.edn` as the local fallback, and an
      explicit host/port/secret from config for non-co-located clients, which cannot read the
      host's filesystem. Writing both now is what stops a second connect path appearing later
- [ ] Make the autostart race safe: an atomic `CREATE_NEW` / `FileLock` single-instance lock,
      with the loser waiting for the winner's `daemon.edn` rather than failing
- [ ] Spawn detached, redirect to `<PA_HOME>/logs/daemon.log`, poll for a successful
      `:client/hello` on a bounded budget, and on timeout print the tail of that log —
      "connection refused" after a silently crashed core is a miserable first run
- [ ] `ada install-agent`: a launchd LaunchAgent (`RunAtLoad` + `KeepAlive`) invoking
      `ada daemon`, logging to `<PA_HOME>/logs/daemon.log`. Set `ExitTimeOut` above the 120 s
      a stopping core may spend extracting and naming, or launchd kills it halfway
- [ ] Handle the `ada stop` / `KeepAlive` interaction: a managed core is restarted immediately,
      so `ada stop` has to detect one and say so rather than appearing to do nothing
- [ ] Package the core as an uberjar, or at least a precomputed classpath — a `KeepAlive` job
      that re-resolves deps from a git checkout on every restart fails exactly when the
      checkout is mid-edit. The installed artifact must not be the working tree
- [ ] Keep the transport free of raw-socket assumptions so a web client's assets can later be
      served from the same http-kit port
- [ ] Tests: a `daemon.edn` naming a dead pid is recovered from, not fatal — the client starts
      a fresh core and overwrites it; two clients starting concurrently end up attached to one
      core, and the loser waits rather than erroring

### Group 7 — TUI as client

Last, because converting the TUI against a protocol that is still moving means converting it
twice.

- [ ] Convert the TUI to a protocol client: `pa.ui.subscribe`'s three `charm/cmd` watchers park
      on socket-fed channels instead of in-process ones, and `dispatch!` becomes a send. The
      charm `update-model` message types (`:runtime/db-updated`, `:llm/delta`,
      `:log/appended`) stay exactly as they are — that is the payoff for the seam already being
      in the right place
- [ ] Open the live preview on `:turn/in-flight?` instead of on Enter, so every client shows a
      reply being written, whichever of them asked
- [ ] Keep an in-process mode for development: the same client code against direct channels, no
      socket. The REPL workflow must not require a running daemon
- [ ] The in-process mode takes the single-instance lock (decision 11), and reports a running
      daemon instead of starting beside it
- [ ] Remove `core` from `ui-tui/deps.edn`, and `:app/quit-ready?` and `:app/quit-requested`
      with it. The dispatcher's `halt-key!` then always extracts, once
- [ ] Update `CLAUDE.md` and any developer docs for the `ada` subcommands

## Notes

- **Sequencing is dependency-ordered, not preference-ordered.** Groups 1 and 2 must land before
  Group 3: `:db/rev` and `project-for-client` are what `:client/hello` returns, and the
  renames touch every test file that asserts on db shape — doing them after the protocol exists
  means renaming through a serialization layer.
- **Group 3 is fully testable without Group 4.** `pa.protocol` depends on no transport by
  design, so the round-trip and allowlist tests run against in-memory transit, and the
  two-client fan-out tests in Group 4 use fake connections rather than real sockets.
- **Group 5 depends on Group 4's connection lifecycle** (last-client-detach needs connections
  to detach from) but not on Group 6 — `ada stop` closing the open session is wired in Group 6,
  while the grace period is Group 5.
- **The split is in two halves.** Group 1b enforces the core's boundary from the start; Group 7
  enforces the client's, by removing the TUI's temporary dependency on `core`.
- **Watch the test suite through Group 2.** The renames touch `pa.ui.view`, `pa.ui.app`,
  `pa.scheduler.handlers`, and `pa.runtime.handlers` tests. Landing them as one mechanical
  commit keeps the diff reviewable and separates rename noise from behavior change.
- **Two roadmap items were audits, and both found something.** Logging: the file never rotated.
  Scheduler: overdue repeating tasks fired once per missed interval, and an exception in one
  task (a full disk, say) ended the ticker for good. All three are fixed.
- **The heartbeat cadence itself is sound for a long-running process**: due times are wall-clock
  and stored on disk, so neither uptime nor sleep shifts them. What remains startup behavior is
  reading `system/heartbeat.md`. A job added there is registered at the next start, and changing
  the interval of a registered job, or removing it, has no effect until its file in
  `tasks/scheduled/` is deleted. Left as it is; it matters more once restarts are rare.
