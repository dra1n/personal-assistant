# Personal Assistant

A local-first personal cognitive assistant — a long-running terminal application in Clojure that accumulates knowledge about its user, maintains a persistent identity, and operates through an explicit, inspectable architecture.

See [PROJECT.md](PROJECT.md) for the full vision, architecture decisions, and roadmap.

---

## Requirements

- **Java 21+** — check with `java -version`
- **Clojure CLI 1.12+** — check with `clojure --version` · [install](https://clojure.org/guides/install_clojure)

---

## Running

Start the app:

```sh
clojure -M:run
```

Press `Ctrl+C` to quit. `bin/ada` does the same from any directory; link it into your `PATH`.

### As a daemon

The core can also run on its own, for clients to connect to. The terminal client does not
connect to it yet, so stop one before opening the other.

```sh
ada start           # in the background
ada status
ada logs
ada stop            # saves the open session first
ada daemon          # in the foreground
ada install-agent   # start at login and keep running (macOS)
```

### Portal (data inspector)

By default Portal is disabled. Set `PORTAL_ENABLED=true` to open it alongside the app:

```sh
# VS Code extension (default launcher)
PORTAL_ENABLED=true PORTAL_LAUNCHER=vs-code clojure -M:run

# Browser
PORTAL_ENABLED=true PORTAL_LAUNCHER=browser clojure -M:run
```

The VS Code launcher requires the [Portal VS Code extension](https://github.com/djblue/portal) to be running.

---

### REPL (editor-driven development)

Start the nREPL server:

```sh
clojure -M:dev:nrepl
```

Then connect Calva (`Ctrl+Alt+C Ctrl+Alt+C`) or CIDER (`M-x cider-connect`) to `localhost:7888`.

For a terminal REPL prompt:

```sh
clojure -M:dev -e "(require 'user)" -r
```

Once in the REPL:

```clojure
(start)   ; start all components
(stop)    ; halt cleanly
(reset)   ; stop + reload + start
(system)  ; inspect live system map
```

---

## Tests

```sh
bin/test         # every module
bin/test core    # one
```

---

## Project Layout

```
protocol/      — what the core and its clients share (.cljc)
core/          — the assistant itself, without a UI
ui-tui/        — the terminal client
app-tui/       — core and terminal client in one process; REPL helpers in dev/
test-runner/   — finds and runs a module's tests
spec/          — feature specs, plans, validation checklists
deps.edn       — runs the app and the REPL from here; each module has its own
.nrepl.edn     — nREPL port (7888)
```
