# Plan: Phase 11 — Core/UI Split (Daemon + Wire Protocol)

Task groups are organized by deliverable rather than by roadmap heading — each group ends
somewhere testable, and roadmap bullets fold into whichever group ships them. Each group
folds in its own tests; a group is done only when it is tested.

## Task groups

### Group 1 — Decisions & hygiene sweep

Settles the open questions before code depends on them, and fixes the unbounded-growth bugs
the daemon creates. None of this is protocol work — it is the category of bug that is cheaper
to sweep before the split than to debug through a socket afterwards.

- [ ] Settle and record in `requirements.md`: the `:conversation` wire growth policy (window
      via an op vs. full sends until measured), where `dev/` lands after the module split,
      whether last-client-detach closes the active session or leaves it open for the next
      client, and what `/load` and `/save` mean with two clients attached — Phase 10 builds
      both single-client, and a second viewer is where they stop being local actions
- [ ] Cap `:events/recent` at a bounded tail (~500) in `pa.runtime.dispatcher/process-event!`
      — every event is conj'd forever today, carrying full payloads (LLM responses, tool
      results) because handlers pass the whole event to `:event/store`
- [ ] Document the replay tradeoff at the cap site: in-memory `replay` over `:events/recent`
      currently spans the whole session; capped, a full replay goes to disk instead, which is
      already supported — `(replay initial-db (storage.events/load-events path))` does the
      same job against `events.edn`, the durable copy `:events/recent` duplicates
- [ ] Cap `pa.state.db/trace-log` — the identical unbounded-`conj` shape, written by the
      tracing and effect-tracing interceptors on every single event
- [ ] Restore `:conversation` at startup: replay the active session's
      `pa.storage.events/load-events` through `pa.runtime.replay/replay` on start, instead of
      `initial-db`'s empty vector plus a dispatcher init that replays only history, identity,
      and settings. Decide what a core restarting with no active session shows a client — the
      last saved session, or an empty conversation waiting on a first message
- [ ] Bound `:conversation` in memory — the durable copy on disk is exactly what makes
      dropping the head safe. Distinct from the wire-size question above
- [ ] Audit `pa.scheduler.core`'s `ig/init-key` overdue-job catch-up and the 24h/7d heartbeat
      cadence (`pa.scheduler.heartbeat`) as long-running behavior rather than startup behavior
- [ ] Audit the Timbre file appender (`pa.logging`) for rotation — a per-session log file
      becomes a per-month log file
- [ ] Tests: `:events/recent` and `trace-log` stay bounded across N events; a restart replays
      `events.edn` into a `:conversation` matching the pre-restart tail

### Group 2 — Runtime state shape & fan-out

Makes core state safe to broadcast to N consumers: keys named for what they are rather than
who reads them, a revision counter, a projection, and mults replacing the two pieces of
global JVM state that only ever supported one consumer.

- [ ] Rename `:ui/notifications` → `:notifications/pending` across `pa.state.db/initial-db`,
      `pa.state.transitions/{add,clear,dismiss}-*`, `pa.state.queries/notifications`,
      `pa.ui.view`, and the affected tests. These are reminders coming due
      (`pa.scheduler.handlers`) — facts about the world that belong on every attached UI, and
      dismissing one anywhere should dismiss it everywhere
- [ ] Leave command usage errors (`pa.commands.handlers`, `:command/rejected`) in the same
      bucket: with a single user, a stray warning flashing on a second screen costs nothing
      worth the extra key
- [ ] Rename `:ui/history` → `:history/entries` across `pa.state.db`,
      `pa.state.transitions/{set,append}-history`, `pa.runtime.handlers`' duplicate check, and
      `pa.ui.app` recall — matching the vocabulary the entries (`:history/text`) and effect
      (`:history/append`) already use
- [ ] Remove `:app/quit-ready?` from the broadcast db; it becomes the reply to a
      `:session/extract` op (Group 3), with core-side idempotency as a private guard
- [ ] Add a monotonic `:db/rev` counter incremented in the `:db` effect
      (`pa.runtime.executor`)
- [ ] Include Phase 10's `:session/current` in the projection, and push a state update on
      `/load` — switching sessions replaces the conversation wholesale, and every attached
      client has to follow rather than keep rendering the old one
- [ ] Implement `project-for-client` — the db minus what no UI reads (`:events/recent`,
      `:tool/results`; `trace-log` is a separate atom and was never in a snapshot). Snapshots
      are cheap in-process thanks to structural sharing; over a socket every unread key is
      re-serialized on every transition, and projection is where that cost is paid once
- [ ] Replace the `tap>` state broadcast with an `async/mult` owned by a core component
      (`pa.runtime.interceptors/db-tap-interceptor`); each connection taps it with its own
      `sliding-buffer 1`. Keep the `tap>` emission alongside it — Portal (`pa.observability`)
      is a legitimate second consumer and must not lose the feed
- [ ] Give the log stream one appender installed once at core startup feeding a mult;
      connections tap it with their own dropping buffers instead of each calling
      `merge-config!` (`pa.ui.core` today)
- [ ] Convert `:ui/deltas` (`resources/system.edn`) to a mult on the same pattern — already a
      shared channel between dispatcher and UI, so it needs fan-out, not restructuring
- [ ] Resolve `logging/set-console!`: `pa.core/-main` and `pa.ui.core` both silence stdout
      because the TUI owns the terminal. A core with no attached UI has no such constraint and
      should log to stdout normally; move that decision into the client
- [ ] Tests: two taps on each mult both receive; `project-for-client` drops the unread keys;
      `:db/rev` advances once per `:db` effect

### Group 3 — `pa.protocol` and the op surface

The wire contract itself, as a core namespace that depends on no transport. Testable end to
end before a socket exists.

- [ ] `pa.protocol` — envelope construction and validation via `clojure.spec`, matching the
      existing `make-event` / `validate!` shape in `pa.runtime.events`. Four message kinds:
      `:event` and `:op` client→core, `:state` / `:stream` / `:reply` core→client
- [ ] Allowlist of client-originable event types: `:user/message`, `:command/*`, and
      `:notifications/clear`. `:app/quit-requested` is excluded — it means "end this process",
      which is no longer a thing a client gets to say
- [ ] Op `:session/hello` — returns identity, settings, command list, active LLM model name,
      and the current projected snapshot + `:db/rev`
- [ ] Ops `:commands/list`, `:history/page`, `:mcp/resources`
- [ ] Serve off core components what the TUI reads directly today: `pa.ui.core`'s init pulls
      `(mcp/all-resources mcp)` for @-mention completion and `(:model llm)` for the header, so
      `:pa.ui/terminal`'s `:mcp` and `:llm` refs both go. The model name rides on
      `:session/hello`; the resource list gets its own op *and* a push, because MCP servers
      reconnect and restart mid-session and a one-shot hello payload would quietly go stale
- [ ] Op `:session/extract` — replaces both of today's triggers: ctrl+c dispatching
      `:app/quit-requested` (whose handler runs `:extraction/run` with `:quit? true` and flips
      `:app/quit-ready?`) and `ig/halt-key!` on the dispatcher falling back to a `:done`
      promise with a silent 120s block. Neither survives the split: the flag broadcasts to
      every client and the promise does not cross a socket
- [ ] Keep the extraction double-run guard core-side so concurrent asks stay idempotent, and
      give a timeout an observable `:op/status` a client can actually render
- [ ] Move slash-command parsing server-side: clients send raw text, the core runs
      `pa.commands.parse` + `pa.commands.registry` and answers with an event.
      `pa.ui.app`'s `command-event` call and its hand-built `:command/rejected` go away
- [ ] Reconnect and resync: a client presents its last `:db/rev` on `:session/hello`; the core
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
      transport serves both a local desktop client and, later, a phone. Add the http-kit
      dependency — `hato` is client-only today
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
- [ ] Verify SQLite WAL (enabled in Phase 6) and the `events.edn` write lock
      (`pa.storage.events` locks in-process only) hold with a REPL and the daemon both live —
      the two-process case Phase 6 anticipated but never exercised. Phase 10's per-session
      logs narrow the collision to "both processes have the same session active", which makes
      it rarer and easier to miss
- [ ] Tests: two fake connections both receive the snapshot for a `:user/message` dispatched
      by one of them; a connection that never drains drops its own frames while others keep
      receiving; `:notification/dismiss` from one connection clears it from the other's next
      snapshot

### Group 5 — Detach vs. shutdown

The one place the daemon changes user-visible semantics rather than plumbing.

- [ ] `/quit` and `Ctrl-C` in a client mean *detach*: the connection closes and the core keeps
      running. Shutdown is `ada stop` (or `launchctl`) only
- [ ] Implement the Group 1 decision on last-client-detach: if it closes the active session,
      run the close behind a debounce that a reconnect within a few minutes cancels, and force
      it on `ada stop`. Extraction itself is already session-scoped from Phase 10 — this phase
      supplies the trigger, not the semantics
- [ ] Make the debounced path correct with no client ever attached — not because the
      scheduler advances the conversation (Phase 10 established that nothing scheduled writes
      to `:conversation`), but because a core that boots, promotes a crashed session, and is
      never connected to must still reach a consistent state
- [ ] No idle shutdown, ever: assert the core survives the last detach
- [ ] Tests: a client disconnect leaves the dispatcher and scheduler running; a reconnect
      inside the debounce window cancels the pending extraction; a scheduler-raised
      notification survives having no clients; two clients issuing `:session/extract`
      concurrently run it once and both get a reply; one client detaching or extracting leaves
      every other client's session untouched (the `:app/quit-ready?` regression, asserted
      directly)

### Group 6 — Process launch & lifecycle

- [ ] `ada daemon` — run the core in the foreground, logging to stdout. The only true entry
      point: everything else either spawns exactly this command or connects to something that
      did, and nothing in `pa.daemon` may depend on who invoked it
- [ ] `ada` with no subcommand keeps meaning "attach the TUI", autostarting a core if none is
      running, so today's single-command UX survives the split
- [ ] Sibling subcommands for what autostart cannot cover: `ada status`, `ada stop`, `ada logs`
- [ ] Discovery via `<PA_HOME>/daemon.edn` — `{:pid :port :started-at :version}`, written at
      startup and removed on clean halt. The client checks pid liveness before trusting it (a
      `kill -9` leaves the file behind) and aborts on a version mismatch with an actionable
      message rather than a transit decode error
- [ ] One connect function covering both paths: `daemon.edn` as the local fallback, and an
      explicit host/port/secret from config for non-co-located clients, which cannot read the
      host's filesystem. Writing both now is what stops a second connect path appearing later
- [ ] Make the autostart race safe: an atomic `CREATE_NEW` / `FileLock` single-instance lock,
      with the loser waiting for the winner's `daemon.edn` rather than failing
- [ ] Spawn detached, redirect to `<PA_HOME>/logs/daemon.log`, poll for a successful
      `:session/hello` on a bounded budget, and on timeout print the tail of that log —
      "connection refused" after a silently crashed core is a miserable first run
- [ ] `ada install-agent`: a launchd LaunchAgent (`RunAtLoad` + `KeepAlive`) invoking
      `ada daemon`, logging to `<PA_HOME>/logs/daemon.log`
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

### Group 7 — Module split & TUI as client

Last, because it is the step that proves everything above: the boundary check only means
something once core and UI are separately resolvable.

- [ ] Restructure into `core/`, `ui-tui/`, and `app-tui/` with `tools.deps` `:local/root` —
      the low-ceremony option that keeps Calva, clj-kondo, and LSP working unchanged
- [ ] Split `resources/system.edn` into a core fragment plus a per-app overlay that adds the UI
      components, via aero `#include` or a merge in `pa.config/system-config`
- [ ] Keep `runner.clj`'s test auto-discovery working across modules
- [ ] Convert the TUI to a protocol client: `pa.ui.subscribe`'s three `charm/cmd` watchers park
      on socket-fed channels instead of in-process ones, and `dispatch!` becomes a send. The
      charm `update-model` message types (`:runtime/db-updated`, `:llm/delta`,
      `:log/appended`) stay exactly as they are — that is the payoff for the seam already being
      in the right place
- [ ] Keep an in-process mode for development: the same client code against direct channels, no
      socket. The REPL workflow must not require a running daemon
- [ ] Place `dev/` per the Group 1 decision — either it belongs to `app-tui` and keeps handing
      the REPL the fused graph, or it splits so `core` carries its own daemon-only prep
- [ ] Remove `de.timokramer/charm.clj` from `core/deps.edn` and confirm core compiles and its
      full suite passes without it
- [ ] Update `CLAUDE.md` and any developer docs for the new module layout and `ada` subcommands

## Notes

- **Sequencing is dependency-ordered, not preference-ordered.** Groups 1 and 2 must land before
  Group 3: `:db/rev` and `project-for-client` are what `:session/hello` returns, and the
  renames touch every test file that asserts on db shape — doing them after the protocol exists
  means renaming through a serialization layer.
- **Group 3 is fully testable without Group 4.** `pa.protocol` depends on no transport by
  design, so the round-trip and allowlist tests run against in-memory transit, and the
  two-client fan-out tests in Group 4 use fake connections rather than real sockets.
- **Group 5 depends on Group 4's connection lifecycle** (last-client-detach needs connections
  to detach from) but not on Group 6 — `ada stop` forcing an extraction is wired in Group 6,
  while the debounce and the guard are Group 5.
- **Group 7 is deliberately last.** The boundary check in Design decision 5 is only meaningful
  once the modules are separate, and converting the TUI against a protocol that is still moving
  means converting it twice.
- **Watch the test suite through Group 2.** The renames touch `pa.ui.view`, `pa.ui.app`,
  `pa.scheduler.handlers`, and `pa.runtime.handlers` tests. Landing them as one mechanical
  commit keeps the diff reviewable and separates rename noise from behavior change.
- **Two roadmap items are audits, not changes** (scheduler session-start assumptions, Timbre
  appender rotation). If either turns up nothing, record that conclusion in this file rather
  than silently checking the box — a future reader needs to know it was looked at.
