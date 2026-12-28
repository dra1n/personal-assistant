# Validation: Phase 11c — OS Notifications

## Definition of done

A reminder that comes due with no terminal open appears as a macOS notification, and can be
dismissed, snoozed or opened from there. Without the app, or with permission refused, the core
behaves as it did in Phase 11b.

## Checklist

### Tests

- [x] A reminder that comes due is shown; one loaded at startup is not
- [x] Dismissing and clearing remove the notifications of the reminders among what was pending
- [x] Snoozing schedules the same reminder and saves it before the old one is deleted
- [x] Snoozing one that is no longer pending does nothing
- [x] What each button reports becomes the right event; anything unknown is ignored
- [x] The app is started again when it ends, and ends with the core
- [x] Without the app the core starts and reminders work

### Behaviors, seen on a real Mac

- [x] A reminder appears with no terminal open
- [x] A click opens the assistant
- [x] Snooze takes the reminder away, and it comes back when it said
- [ ] Dismiss does what it says
- [x] Dismissing in a client removes the notification
- [x] The app ends when the core is killed with `kill -9`
- [x] Permission after a rebuild: kept, or asked for again, and written down
- [x] It works under launchd

### Integration

- [ ] Reminders, heartbeat jobs and sessions work as before; the app does not keep a session open
- [ ] CI is green on Linux and macOS

## Merge criteria

1. Everything above is ticked.
2. The behaviors were seen, not only tested.
