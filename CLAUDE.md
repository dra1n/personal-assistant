# Personal assistant

A Clojure terminal assistant on an event-driven, re-frame-style runtime.
`PROJECT.md` explains the design and why; `spec/roadmap.md` and `spec/<phase>/`
say what is being built. Read the relevant phase spec before changing its code.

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
- **Replay applies only `:db`.** Anything `:conversation` needs in order to be
  rebuilt must be in an event stored with `:event/store`.
- **The dispatcher loop must not block.** Effects that call a model or the network
  run in a `future` and dispatch their result. The active session, or anything
  else, may have changed by the time it arrives.

## Tests

    PA_HOME=$(mktemp -d) clojure -M:test

- Always set `PA_HOME`. `pa.system-test` starts the real system, and without it
  that means the real `~/.config/personal-assistant`: its log, database and
  scheduled tasks.
- `test/runner.clj` finds `*_test.clj` files itself; do not register namespaces.
- Test a decision by calling its handler, and an effect by what it dispatches.
