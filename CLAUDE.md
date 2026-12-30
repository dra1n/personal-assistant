# Personal assistant

A Clojure terminal assistant on an event-driven, re-frame-style runtime.
`PROJECT.md` explains the design and why; `spec/roadmap.md` and `spec/<phase>/`
say what is being built. Read the relevant phase spec before changing its code.

## Modules

    protocol/   what core and its clients share; depends on neither, all .cljc
    core/       the assistant, with no UI library on its classpath
    ui-tui/     the terminal client
    app-tui/    both in one process, for development, and dev/
    notifier-macos/  Ada.app, in Swift: posts reminders as macOS notifications

Core never requires a UI namespace, and `ui-tui` never requires core: it knows only
what the protocol carries. Each module's tests run without the other, so a require
that crosses the line fails there.
Core's components are in `core/resources/system.edn`; an app adds its own in a
fragment (`app-tui/resources/app-tui.edn`).

`Ada.app` is a child process of the daemon, not a client: `pa.notifier` runs it and says
what its buttons mean. It decides nothing itself.

## Architecture rules

    event → coeffects → handler (decides) → effects (do I/O) → events

- **Handlers decide, effects act.** A handler is a function of its coeffects that
  returns an effects map. It does no I/O of its own.
- **An effect never executes another effect.** It does one piece of I/O and
  dispatches an event saying what it found; a handler decides what follows.
  `pa.runtime.effect-composition-test` enforces this.
- **An effect something waits on always reports back**, on failure too. Shutdown
  waits for `:extraction/done`, and a path that never leads there hangs it.
- **State changes only through the `:db` effect.** (The dispatcher's append to
  `:events/recent` is the one exception.) Change its shape in
  `pa.state.transitions` and read it through `pa.state.queries`.
- **Clients see only what `pa.state.projection` lists.** A key a UI needs has to be
  added there.
- **Clients send only what `pa.protocol` lists.** What a person types arrives as
  `:input/submitted`, and the core decides whether it is a message or a command. A
  change that an older client would misread raises `pa.protocol/version`.
- **Replay applies only `:db`.** Anything `:conversation` needs in order to be
  rebuilt must be in an event stored with `:event/store`.
- **The dispatcher loop must not block.** Effects that call a model or the network
  run in a `future` and dispatch their result. The active session, or anything
  else, may have changed by the time it arrives.

## Running

    bin/ada             # a terminal client; starts the core if none is running
    bin/ada daemon      # the core alone, in the foreground
    clojure -M:run      # both in one process, as the REPL has them
    bin/ada help        # start, status, stop, logs, install-agent, install-notifier

The core keeps running when clients quit, with the code and environment it started
with: `ada stop` before trying a change to it. One core per `PA_HOME`: a second, a REPL's included, is refused. To run one beside
another, give it its own `PA_HOME`.

## Tests

    bin/run-tests       # every module
    bin/run-tests core  # one

- `bin/run-tests` runs each module on its own classpath and sets a temporary
  `PA_HOME`. When running tests any other way, set it yourself: `pa.system-test`
  starts the real system, and without it that means the real
  `~/.config/personal-assistant`: its log, database and scheduled tasks.
- The runner (`test-runner/`) finds `*_test.clj` and `*_test.cljc` files itself;
  do not register namespaces.
- Test a decision by calling its handler, and an effect by what it dispatches.
