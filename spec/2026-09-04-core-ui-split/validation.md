# Validation: Phase 11 — Core/UI Split (Daemon + Wire Protocol)

## Definition of done

A long-lived core process runs independently of any UI: `ada daemon` starts it,
`ada` attaches the TUI over a loopback WebSocket carrying transit frames, and `Ctrl-C` or
`/quit` in the TUI detaches without touching the core. Reattaching resumes the same
conversation from a projected snapshot keyed by `:db/rev`. Two clients attached at once both
see every state transition, and neither can tear the other down. The scheduler fires with
nobody connected and its notification is waiting on the next client's `:session/hello`.
`core/` compiles and its full test suite passes with `de.timokramer/charm.clj` absent from its
`deps.edn` — the boundary is enforced by the dependency graph, not by discipline. Nothing in
runtime state grows without bound over a month-long process.

## Checklist

### Tests

- [ ] Protocol round-trip: every client-originable event and every op survives transit
      encode/decode with keywords, namespaced keys, and `Instant` intact
- [ ] Rejection: an event type outside the client allowlist is refused, not dispatched —
      including `:app/quit-requested`, which is deliberately not client-originable
- [ ] Two-client fan-out: two fake connections both receive the state snapshot for a
      `:user/message` dispatched by one of them, and both see a reminder notification raised by
      the scheduler with no client involved
- [ ] Dismiss-everywhere: `:notification/dismiss` from one connection removes it from the
      other's next snapshot
- [ ] Backpressure: a connection that never drains drops its own frames and does not block the
      dispatcher — assert other connections keep receiving
- [ ] Reconnect: a client that drops and re-`hello`s gets a snapshot consistent with the
      current `:db/rev`; interleaved deltas missed while disconnected do not corrupt the
      rendered conversation
- [ ] Extraction op, if Group 1 keeps it: two clients issuing `:session/extract` concurrently run it once and both
      get a reply; the guard holds and neither observes the other's run as state
- [ ] No cross-client teardown: one client detaching, or asking for extraction, leaves every
      other client's session untouched — the `:app/quit-ready?` regression, asserted directly
- [ ] Boundary: `core` compiles and its full test suite passes with `de.timokramer/charm.clj`
      absent from its `deps.edn`
- [ ] Stale `daemon.edn`: a file naming a dead pid is recovered from, not fatal — the client
      starts a fresh core and overwrites it
- [ ] Autostart race: two clients starting concurrently end up attached to one core, and the
      loser waits rather than erroring
- [ ] Detach is not shutdown: a client disconnect leaves the dispatcher and scheduler running,
      a reconnect inside the grace period cancels the pending close, and a
      scheduler-raised notification survives having no clients
- [ ] Bounded growth: `:events/recent` and `pa.state.db/trace-log` stay at their caps across
      an event volume well past the bound
- [ ] Restart: a restarted core shows what the Group 1 decision says it should, and the session
      open before it stopped is saved and loads back in full with `/load`
- [ ] Restart after a crash: with the lock held, recovery closes the session that just crashed
      on the first restart, however recently it was written to
- [ ] An overdue repeating task fires once, not once per missed interval
- [ ] Session switch under two clients: `/load` from one connection replaces the conversation
      in the other's next snapshot rather than leaving it rendering the old session
- [ ] Projection: `project-for-client` returns only the keys it lists, including
      `:session/current` and `:sessions/saved`; the result encodes to transit even while a
      shutdown is waiting; and `:db/rev` advances exactly once per `:db` effect
- [ ] Fan-out mults: two independent taps on the state, log, and delta mults each receive, and
      the `tap>` emission Portal depends on still fires
- [ ] Server-side command parsing: raw text from a client produces the same event
      `pa.ui.app`'s `command-event` produced, and an unknown command produces
      `:command/rejected` from the core rather than the client
- [ ] The existing suite passes unchanged in substance after the `:ui/notifications` →
      `:notifications/pending` and `:ui/history` → `:history/entries` renames

### Behaviors

- [ ] `ada daemon` runs the core in the foreground logging to stdout, with no UI namespace
      loaded and no terminal ownership assumed
- [ ] `ada` with no subcommand attaches the TUI and autostarts a core when none is running,
      preserving today's single-command UX
- [ ] `ada status`, `ada stop`, and `ada logs` each do something useful against a running core,
      and something legible against a stopped one
- [ ] `ada stop` against a launchd-managed core detects the `KeepAlive` job and says so rather
      than appearing to do nothing
- [ ] A failed autostart prints the tail of `<PA_HOME>/logs/daemon.log` rather than
      "connection refused"
- [ ] A version mismatch between client and core produces an actionable message, not a transit
      decode error
- [ ] `ada stop` and a launchd stop both let the open session be extracted, named and saved
- [ ] `ada install-agent` writes a working LaunchAgent that survives a logout/login and a
      `kill -9` of the core
- [ ] A reminder that comes due with no client attached is recorded in runtime state and
      surfaces on the next `:session/hello` — recorded, not pushed; no OS notification is
      expected
- [ ] A slow or wedged client degrades only itself; the other client's conversation continues
      at full speed

### Integration

- [ ] **TUI in daily use over the socket**: a full conversation with tool calls and MCP
      resources works end to end over the wire; @-mention completion is served by
      `:mcp/resources` and refreshes when an MCP server restarts mid-session; the header shows
      the model name from `:session/hello`
- [ ] Two TUIs attached to one core simultaneously: both render the same conversation, a
      message typed in one appears in the other, and quitting one leaves the other alive
- [ ] Two TUIs and a session switch: `/load` in one is visible in the other, and the header in
      both shows the session that is actually active
- [ ] The in-process development mode runs the same client code against direct channels with no
      daemon, and the REPL workflow (`start` / `stop` / `reset`) still works
- [ ] SQLite WAL and the per-session `events.edn` write lock hold with a REPL and the daemon
      both live, including the case both processes have the same session active — the
      two-process case Phase 6 anticipated but never exercised
- [ ] `runner.clj` test auto-discovery finds and runs tests across `core/`, `ui-tui/`, and
      `app-tui/`
- [ ] Portal still receives the state feed alongside the mult
- [ ] The packaged artifact (uberjar or precomputed classpath) starts a core without resolving
      deps from the working tree, and a `git checkout` mid-edit does not take the core down

## Merge criteria

All of the following must be true:

1. Every item under **Tests** is green in CI and in a clean local run.
2. `de.timokramer/charm.clj` does not appear in `core/deps.edn`, and `core`'s full suite passes
   without it. This is blocking, not advisory — it is the only mechanical guarantee that the
   boundary is real.
3. The TUI has been used for real work over the socket: a full conversation with tools and MCP,
   `Ctrl-C` detaching without killing the core, and a reattach within the grace period, if
   there is one, resuming the same conversation and the same active session.
4. A reminder scheduled to fire with no client attached has been observed being recorded and
   then surfacing on the next connect.
5. No unbounded `conj` remains on any runtime-state collection, and a restarted
   core behaves as Group 1 decided without losing the session that was open.
6. The open decisions from Group 1 — `:conversation` wire growth policy, `dev/` placement,
   whether last-client-detach closes the active session, what `/load` and `/save` mean with
   two clients attached, and the four Phase 10 raised — are recorded in `requirements.md` with their rationale, not
   left implicit in code.
7. Phase 10 (Session Management) is merged. This phase assumes session-scoped extraction and
   per-session event logs, and builds the multi-client half of `/load` on top of them.
8. Phase 11's roadmap checkboxes are updated to `[x]`, and any audit item that turned up
   nothing has that conclusion written down rather than silently ticked.
