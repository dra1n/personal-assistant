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
- [x] `runner.clj` auto-discovers tests in every module, and `bin/run-tests` runs them all, each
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

The wire contract itself, in the shared `protocol/` module, which depends on no transport.
Testable end to end before a socket exists.

- [x] `pa.protocol` — constructors and specs for the four message kinds: `:event` and `:op`
      client→core, `:state` / `:stream` / `:reply` core→client. `accept` is what the core puts
      every incoming message through: it refuses what is not listed and drops keys that are not
- [x] Allowlist of client events: `:input/submitted` for everything typed (messages and commands
      alike), `:notifications/clear` and `:notification/dismiss`
- [x] Op `:client/hello` — returns the protocol version, the projected snapshot with its
      `:db/rev` (identity and settings are in it), the model name, the commands and the MCP
      resources. A different protocol version gets an error that says which side to update
- [x] Op `:client/bye` — accepted and acknowledged. Group 5 gives it its effect
- [x] No `:commands/list` or `:mcp/resources` op, and no push: both lists are in the hello.
      Neither changes while the core runs, because MCP servers connect before any client can and
      are not reconnected. Reconnecting them would need a push added here
- [x] Commands are sent as data. `:current-fn` became `:setting`, the key of the setting the
      command switches, and `:options-fn`, which nothing called, is gone
- [x] `pa.protocol.wire` — transit, behind `encode` and `decode`. Every date arrives as an
      `Instant`, to the millisecond (`js/Date` in ClojureScript)
- [x] `:pa.runtime/clients` answers the messages. The TUI goes through it already: its `:mcp` and
      `:llm` refs are gone, and it holds no command registry. It still dispatches
      `:app/quit-requested` itself, until Group 7
- [x] Slash commands are parsed in the core, by the `:input/submitted` handler
- [x] The live preview opens on `:turn/in-flight?` instead of on Enter, moved here from Group 7:
      a client that sends raw text cannot know whether a reply is coming
- [x] Reconnect and resync: a client says hello again and gets a full snapshot. It does not
      present its last `:db/rev`, which could change nothing in the answer
- [x] The echo rule, in the protocol namespace: clients do not draw a sent message until it comes
      back. Deduplicating on `:event/id` is not offered, since conversation entries carry no id
- [x] Saved sessions reach clients by name, without their folder's path
- [x] Tests: every client event and op, and each kind of core message, through transit; anything
      not listed refused rather than dispatched

### Group 4 — Transport & daemon process

Run it with `clojure -M:daemon` until Group 6 adds `ada daemon`. Until Group 7 the TUI cannot
connect to it.

- [x] `pa.server` — http-kit WebSocket server on 127.0.0.1, one message per text frame. WebSocket
      rather than a Unix socket because one transport serves both a local desktop client and,
      later, a phone
- [x] Connections, in `pa.runtime.clients/connect!`, know nothing of sockets, so Group 7's
      in-process mode can use them too. Nothing is sent or accepted before a hello
- [x] Per-connection backpressure: each connection has its own dropping buffers. http-kit queues
      without limit, so each frame is followed by a ping and at most 16 may be unanswered. A
      client that leaves them so for 30 s is disconnected; one that has gone silent is noticed
      within about 30 s, which Group 5 needs to tell that a connection was lost
- [x] Shared secret, sent as `Authorization: Bearer` when connecting. `:server :secret` and
      `:server :port` in `config.edn` are optional: without them each start picks a free port and
      a new secret, and clients on this machine read both from `daemon.edn`. A browser cannot set
      that header on a WebSocket, so a web client will need another way to send it
- [x] `pa.daemon` entry point: `system.edn` plus the server, from the fragment
      `core/resources/daemon.edn`
- [x] `pa.instance` — the single-instance lock on `<PA_HOME>/daemon.edn`. The operating system
      holds it, so a crash releases it and no pid has to be checked. Everything starts after it,
      logging included. The daemon, `ada` and the REPL all take it, since it is in `system.edn`
- [x] The five-minute guard in `pa.session.recovery` is gone. It also kept recovery away from the
      session this core had just opened, so the server and the terminal now start after recovery
      has looked
- [x] A second process on the same `PA_HOME` is refused, and told which process has it
- [x] Tests: connections over a real dispatcher, real sockets, and a lock held by another process

### Group 5 — Detach vs. shutdown

The one place the daemon changes user-visible semantics rather than plumbing.

- [x] A client leaving is only that: the core keeps running, and stops when it is told to. Until
      Group 7 the TUI is not a client, so quitting it still ends its process
- [x] `/quit` in the TUI, the same as `Ctrl-C`. It is the client's own command, so `/help`, which
      the core answers, does not list it
- [x] The last client leaving closes the active session through the same path as `/new`: at once
      after `:client/bye`, 10 minutes after a lost connection unless a client connects first.
      `pa.runtime.clients` reports `:client/joined` and `:client/left`; the handlers in
      `pa.session.handlers` decide
- [x] A turn in flight holds the close until its reply is stored. Anything a client asked for that
      opens a session after everyone has left, a slow `/load` for one, is closed as well
- [x] A core nobody connects to needs no path of its own: no scheduler handler touches
      `:conversation` or stores an event
- [x] No idle shutdown
- [x] Tests: all of the above, and a reminder reaching two clients

### Group 6 — Process launch & lifecycle

- [x] `ada daemon` — the core in the foreground, logging to stdout; `--quiet` leaves the log to
      `pa.log`, which rotates, where `daemon.log` does not
- [x] `ada start` — the core in the background, in a process group of its own, so neither `Ctrl-C`
      nor closing the terminal reaches it. Waits until it accepts clients, and otherwise shows the
      end of `<PA_HOME>/logs/daemon.log`, which holds only what starting printed
- [x] `ada status`, `ada stop`, `ada logs`. In bash, so they answer at once. `ada stop` waits for
      the open session to be saved, and signals only a process that is a daemon, since a dead
      core's pid may have gone to something else
- [x] The autostart race needs no lock of its own: both starts may spawn a core, the lock refuses
      one, and both wait for whichever comes up
- [x] `pa.client` in `ui-tui`: one connect function for `ADA_URL` with `ADA_SECRET`, for a core on
      another machine, and for `daemon.edn`. Tells apart a core that is not running, a wrong
      secret and another protocol version
- [x] `clojure -T:build uber` — `target/ada.jar`, compiled; it accepts clients about 2 s after
      starting
- [x] `ada install-agent` / `uninstall-agent` — builds the jar, copies it to `<PA_HOME>/app` and
      registers a LaunchAgent that runs that copy, never the checkout. launchd does not see the
      shell's variables, so installing lists the variables to put in `<PA_HOME>/.env`, which
      the core reads however it is started. `ada stop` on a core launchd keeps running says how to stop it for real
- [x] The transport stays plain http-kit, so assets can later be served from the same port
- [x] Tests: `bin/ada` with real cores, including a stale file, two starts at once and a core that
      cannot start

Not tried: loading the agent into launchd. What it would run was run by hand, with only the
environment it would have.

### Group 7 — TUI as client

Last, because converting the TUI against a protocol that is still moving means converting it
twice.

- [x] The TUI is a protocol client. `pa.ui.core/start!` runs it over what `pa.client/connect!`
      returns, sorting the messages into the channels the watchers in `pa.ui.subscribe` park on.
      The charm message types stay as they were
- [x] A lost connection is shown in the notification panel and tried again every second, with a new
      hello. Enter does nothing meanwhile, and text that could not be sent comes back to the
      input. A core of another version ends the client with the reason. The client never starts
      a core itself after the first time
- [x] `Ctrl-C` and `/quit` close the client at once: there is nothing left for it to wait for
- [x] `ada` with no subcommand runs `ada start`, then the client
- [x] In-process mode, `clojure -M:run` and the REPL: `pa.app-tui/connect!` returns the same shape
      as `pa.client/connect!` for a core in the same process. Messages still go through the wire
      format, so what cannot be encoded shows up in development. No daemon is needed
- [x] It takes the single-instance lock (decision 11), and reports a running daemon instead of
      starting beside it
- [x] `core` is gone from `ui-tui/deps.edn`, and `:app/quit-ready?` and `:app/quit-requested` with
      it. The dispatcher's `halt-key!` always extracts, once: `:app/stopping?` keeps the session
      from also being closed because its last client left
- [x] `CLAUDE.md` and the README describe the `ada` subcommands
- [x] Tests: reconnecting, what a lost connection looks like, the in-process connection, and a core
      stopped just after its last client quit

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
- **An MCP server that connects after its timeout leaves its tools and commands registered**,
  though its connection is closed. Calling one fails. Found while checking whether the command
  list can change; it predates this phase and is not fixed.
