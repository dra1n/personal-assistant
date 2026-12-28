# Validation: Phase 11 — Core/UI Split (Daemon + Wire Protocol)

## Definition of done

A long-lived core process runs independently of any UI: `ada daemon` starts it,
`ada` attaches the TUI over a loopback WebSocket carrying transit frames, and `Ctrl-C` or
`/quit` in the TUI detaches without touching the core. A client that reconnects
within the grace period resumes the same conversation from a projected snapshot keyed by
`:db/rev`; a client launched after the last one quit starts a new session. Two clients attached at once both
see every state transition, and neither can tear the other down. The scheduler fires with
nobody connected and its notification is waiting on the next client's `:client/hello`.
`core/` compiles and its full test suite passes with `de.timokramer/charm.clj` absent from its
`deps.edn` — the boundary is enforced by the dependency graph, not by discipline. Nothing in
runtime state grows without bound over a month-long process.

## Checklist

### Tests

- [x] Protocol round-trip: every client-originable event and every op survives transit
      encode/decode with keywords, namespaced keys, and `Instant` intact
- [x] Rejection: an event type outside the client allowlist is refused, not dispatched —
      including `:app/quit-requested`, which is deliberately not client-originable
- [x] Two-client fan-out: two fake connections both receive the state snapshot for a
      `:user/message` dispatched by one of them, and both see a reminder notification raised by
      the scheduler with no client involved
- [x] Dismiss-everywhere: `:notification/dismiss` from one connection removes it from the
      other's next snapshot
- [x] Backpressure: a connection that never drains drops its own frames and does not block the
      dispatcher — assert other connections keep receiving
- [x] Reconnect: a client that drops and re-`hello`s gets a snapshot consistent with the
      current `:db/rev`; interleaved deltas missed while disconnected do not corrupt the
      rendered conversation
- [x] No cross-client teardown: one client detaching leaves every
      other client's session untouched — the `:app/quit-ready?` regression, asserted directly
- [x] Boundary: `core` compiles and its full test suite passes with `de.timokramer/charm.clj`
      absent from its `deps.edn`
- [x] Stale `daemon.edn`: a file naming a dead pid is recovered from, not fatal — the client
      starts a fresh core and overwrites it
- [x] Autostart race: two clients starting concurrently end up attached to one core, and the
      loser waits rather than erroring
- [x] Detach is not shutdown: a client disconnect leaves the dispatcher and scheduler running,
      quitting the last client closes the session at once but not mid-turn, a reconnect within
      10 minutes of a lost connection cancels the pending close, and a
      scheduler-raised notification survives having no clients
- [x] Bounded growth: `:events/recent` and `pa.state.db/trace-log` stay at their caps across
      an event volume well past the bound
- [x] Restart: a restarted core starts empty, and the session
      open before it stopped is saved and loads back in full with `/load`
- [x] Restart after a crash: with the lock held, recovery closes the session that just crashed
      on the first restart, however recently it was written to
- [x] A saved session continued before a crash has its new turns extracted at the next startup
- [x] An overdue repeating task fires once, not once per missed interval
- [x] Session switch under two clients: `/load` from one connection replaces the conversation
      in the other's next snapshot rather than leaving it rendering the old session
- [x] Projection: `project-for-client` returns only the keys it lists, including
      `:session/current` and `:sessions/saved`; the result encodes to transit even while a
      shutdown is waiting; and `:db/rev` advances exactly once per `:db` effect
- [x] Fan-out mults: two independent taps on the state, log, and delta mults each receive, and
      the `tap>` emission Portal depends on still fires
- [x] Server-side command parsing: raw text from a client produces the same event
      `pa.ui.app`'s `command-event` produced, and an unknown command produces
      `:command/rejected` from the core rather than the client
- [x] The existing suite passes unchanged in substance after the `:ui/notifications` →
      `:notifications/pending` and `:ui/history` → `:history/entries` renames

### Behaviors

- [x] `ada daemon` runs the core in the foreground logging to stdout, with no UI namespace
      loaded and no terminal ownership assumed
- [x] `ada` with no subcommand attaches the TUI and autostarts a core when none is running,
      preserving today's single-command UX
- [x] `ada status`, `ada stop`, and `ada logs` each do something useful against a running core,
      and something legible against a stopped one
- [ ] `ada stop` against a launchd-managed core detects the `KeepAlive` job and says so rather
      than appearing to do nothing
- [x] A failed autostart prints the tail of `<PA_HOME>/logs/daemon.log` rather than
      "connection refused"
- [x] A version mismatch between client and core produces an actionable message, not a transit
      decode error
- [ ] `ada stop` and a launchd stop both let the open session be extracted, named and saved
- [ ] `ada install-agent` writes a working LaunchAgent that survives a logout/login and a
      `kill -9` of the core
- [x] A reminder that comes due with no client attached is recorded in runtime state and
      surfaces on the next `:client/hello` — recorded, not pushed; no OS notification is
      expected
- [x] A slow or wedged client degrades only itself; the other client's conversation continues
      at full speed

### Integration

- [ ] **TUI in daily use over the socket**: a full conversation with tool calls and MCP
      resources works end to end over the wire; @-mention completion and the
      model name in the header come from `:client/hello`
- [x] Two TUIs attached to one core simultaneously: both render the same conversation, a
      message typed in one appears in the other, and quitting one leaves the other alive
- [x] Two TUIs and a session switch: `/load` in one is visible in the other, and the header in
      both shows the session that is actually active
- [x] The in-process development mode runs the same client code against direct channels with no
      daemon, and the REPL workflow (`start` / `stop` / `reset`) still works
- [x] A REPL started on the daemon's `PA_HOME` is refused by the lock and says so, rather than
      recovering the daemon's open session
- [x] `runner.clj` test auto-discovery finds and runs tests across `protocol/`,
      `core/`, `ui-tui/`, and `app-tui/`
- [ ] Portal still receives the state feed alongside the mult
- [x] The packaged artifact (uberjar or precomputed classpath) starts a core without resolving
      deps from the working tree, and a `git checkout` mid-edit does not take the core down

### Still open

- Nothing has been loaded into launchd, so the three items that involve it are open: `ada stop`
  against a managed core, a launchd stop, and the agent surviving a logout and a `kill -9`. The
  command the agent would run was run by hand, and `ada stop` does save the open session.
- Every run of the real app used a stand-in for the model, and no MCP server was connected. Daily
  use over the socket is merge criterion 3.
- Portal itself was not opened. That the state still reaches `tap>` is tested.

## Merge criteria

All of the following must be true:

1. Every item under **Tests** is green in CI and in a clean local run.
2. `de.timokramer/charm.clj` does not appear in `core/deps.edn`, and `core`'s full suite passes
   without it. This is blocking, not advisory — it is the only mechanical guarantee that the
   boundary is real.
3. The TUI has been used for real work over the socket: a full conversation with tools and MCP,
   `Ctrl-C` detaching without killing the core, and a reconnect within the grace period
   resuming the same conversation and the same active session.
4. A reminder scheduled to fire with no client attached has been observed being recorded and
   then surfacing on the next connect.
5. No unbounded `conj` remains on any runtime-state collection except `:conversation`, which
   its session bounds, and notifications and scheduled tasks, which must not be dropped
   silently; and a restarted core starts empty without losing the session that was
   open.
6. The decisions settled in Group 1 are recorded in `requirements.md` with their rationale, and
   the code matches them.
7. Phase 10 (Session Management) is merged. This phase assumes session-scoped extraction and
   per-session event logs, and builds the multi-client half of `/load` on top of them.
8. Phase 11's roadmap checkboxes are updated to `[x]`, and any audit item that turned up
   nothing has that conclusion written down rather than silently ticked.
