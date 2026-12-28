# Requirements: Phase 11c — OS Notifications

## Goal

A reminder that comes due is shown by macOS itself, whether or not a terminal is open. The core runs
all the time since Phase 11, but a reminder nobody is attached for was only recorded, and seen at
the next connection. From the notification it can be dismissed, snoozed, or followed into the
assistant.

## Scope

### In scope

- `Ada.app`, a small Swift app that posts notifications and reports what is clicked.
- Building, signing and installing it with `ada install-agent`, or alone with
  `ada install-notifier`.
- A component of the daemon that runs the app and keeps it running.
- Buttons: Dismiss, Snooze 10 minutes, Snooze 1 hour. A click on the notification opens the
  assistant in a terminal.

### Out of scope

- Other systems than macOS. There the core works as before.
- Signing with a certificate and notarizing, which only giving the app to others needs.
- Notices that are not reminders.
- Snoozing from the terminal client, and snoozing for any other length of time.
- Two cores showing notifications at once. macOS takes their helpers for one app, and may report a
  click to the wrong one, which ignores an id it does not know.
- Finding a terminal that already shows the assistant: a click always opens a new one.

## Design decisions

1. **The app decides nothing.** It is told which buttons to show and what to post, and reports which
   button was pressed for which notification. What that means is up to the core, so most changes
   need no new build of the app.
2. **It is the core's child process, not a client of `pa.protocol`.** A client that is always
   connected would keep the session from ever closing, and would be sent the whole conversation
   with every change. They exchange one JSON object per line over stdin and stdout. The app ends
   when its stdin does, so it cannot outlive a core that was killed.
3. **Only the daemon runs it.** In `system.edn` the component is switched off and `daemon.edn`
   switches it on, so tests and the REPL never show anything. The scheduler depends on it, because
   overdue reminders fire while the scheduler starts.
4. **The notification is an addition.** Whatever goes wrong with it, the reminder is saved and
   pending as in Phase 11b, and the log says what failed. A reminder loaded at startup is not
   posted again: it was when it fired.
5. **Clearing a notification from the screen does not dismiss the reminder.** Only the Dismiss
   button does. Nothing disappears silently (Phase 11b).
6. **A snoozed reminder is the same reminder, due later.** Its task keeps the notification's id. The
   task is saved before the pending reminder is deleted, so a crash in between shows it twice
   rather than never.
7. **A click opens `<PA_HOME>/app/Ada.command`**, which macOS gives to whichever terminal the person
   has chosen for such files. It runs the installed jar, so it needs no checkout.
8. **Permission is asked for while installing**, when somebody is there to answer.

## Context

- A trial on 2026-12-28 (macOS 15.1, no signing certificate) showed that an ad-hoc signed app may
  post notifications from `<PA_HOME>/app/`, also when its binary is started directly. From a folder
  under `/private/tmp` macOS refused it: "Notifications are not allowed for this application".
  Real-run tests therefore need a `PA_HOME` elsewhere.
- Permission survives a changed build, ad-hoc signed again (macOS 15.1). An unchanged source gives
  an identical app.
- Terminal runs a `.command` file by typing its path into a new shell. A shell that asks something as
  it starts, as Oh My Zsh does about updates, takes the first character for the answer, and the
  command fails. Seen in the real run.
- Not seen: a fresh permission question answered while the installer waits. The first one went
  unanswered, the way it waits was changed after that, and macOS asks only once.
- The scheduler looks once a minute, so a snoozed reminder can be up to a minute late.
- `tech-stack.md` has no Swift. It is needed because macOS lets only an app with a bundle post
  notifications with buttons.
