# Personal Assistant

A local-first personal cognitive assistant — a long-running terminal application in Clojure that accumulates knowledge about its user, maintains a persistent identity, and operates through an explicit, inspectable architecture.

See [PROJECT.md](PROJECT.md) for the full vision, architecture decisions, and roadmap.

---

## Requirements

- **Java 21+** — check with `java -version`
- **Clojure CLI 1.12+** — check with `clojure --version` · [install](https://clojure.org/guides/install_clojure)

---

## Running

```sh
bin/ada
```

This opens the assistant in the terminal, and first starts its core in the background if it is
not running. To run `ada` from any directory, link `bin/ada` into a directory on your `PATH`.

Run it in as many terminals as you like: they all show the same conversation. `Ctrl+C` or
`/quit` closes that terminal only. The core keeps running, so reminders still come due, and
the session is saved when the last terminal quits. Opening one after that starts a new
session.

```sh
ada status
ada logs
ada stop            # saves the open session first
ada start           # the core alone, in the background
ada daemon          # the core alone, in the foreground
ada install-agent   # start it at login and keep it running (macOS)
```

### Notifications (macOS)

`ada install-agent` also installs `Ada.app`, with which the core shows reminders as macOS
notifications, whether or not a terminal is open. `ada install-notifier` installs only that, for a
core started in another way. Both need Apple's command line tools (`xcode-select --install`), and
macOS asks once whether Ada may send notifications.

A notification can be dismissed or snoozed, and clicking it opens the assistant in a terminal:
whichever app opens `.command` files, which is Terminal unless you change it in Finder. How long
notifications stay on the screen is set in System Settings, Notifications, Ada.

The core keeps the code, configuration and environment variables it was started with. After
changing any of them, `ada stop`, and the next `ada` starts it afresh.

### API keys

The core takes `OPENAI_API_KEY`, `ANTHROPIC_API_KEY` and any variable that `config.edn` refers to
with `#env` from the environment, or else from `~/.config/personal-assistant/.env`:

```sh
OPENAI_API_KEY=sk-...
```

Make that file readable only by you: `chmod 600 ~/.config/personal-assistant/.env`. A `.env` in
this checkout is read too, and wins over it.

### In one process

```sh
clojure -M:run
```

runs the core and the terminal client together, for development. It needs a core of its own, so
stop a running one first, or set `PA_HOME` to another directory.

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
bin/run-tests       # every module
bin/run-tests core  # one
```

CI runs them on Linux and macOS for every pull request, and starts a core from the packaged jar
(`.github/workflows/ci.yml`).

---

## Project Layout

```
protocol/      — what the core and its clients share (.cljc)
core/          — the assistant itself, without a UI
ui-tui/        — the terminal client
app-tui/       — both in one process, for development; REPL helpers in dev/
notifier-macos/ — Ada.app, which shows reminders as macOS notifications (Swift)
test-runner/   — finds and runs a module's tests
spec/          — feature specs, plans, validation checklists
deps.edn       — runs the app and the REPL from here; each module has its own
.nrepl.edn     — nREPL port (7888)
```
