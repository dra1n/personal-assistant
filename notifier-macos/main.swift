// Shows the core's notifications and reports what is clicked. It decides nothing: the
// core says which buttons there are, and what pressing one means.
//
// One JSON object per line. From the core, on stdin:
//
//   {"buttons": [{"action": "dismiss", "title": "Dismiss"}, …]}    first, once
//   {"show": {"id": "…", "title": "…", "text": "…"}}
//   {"remove": ["<id>", …]}
//
// To the core, on stdout:
//
//   {"authorized": true}                       whether macOS lets it post
//   {"action": "dismiss", "id": "<id>"}        a button, or "open" for the rest of it
//   {"error": "…"}
//
// It ends when stdin does, and so with the core. When macOS starts it, because someone
// clicked a notification an earlier core left behind, there is no stdin and it ends at
// once: the reminder is still pending.

import AppKit
import UserNotifications

struct Button: Decodable { let action, title: String }
struct Show: Decodable { let id, title, text: String }

struct Message: Decodable {
  var buttons: [Button]?
  var show: Show?
  var remove: [String]?
}

struct Report: Encodable {
  var action: String?
  var id: String?
  var authorized: Bool?
  var error: String?
}

/// Callable from any thread. Lines go out whole, because only the main one writes.
func report(_ report: Report) {
  DispatchQueue.main.async {
    guard let line = try? JSONEncoder().encode(report) else { return }
    FileHandle.standardOutput.write(line + Data("\n".utf8))
  }
}

final class Notifier: NSObject, NSApplicationDelegate, UNUserNotificationCenterDelegate {
  private let center = UNUserNotificationCenter.current()
  private let category = "reminder"

  func applicationDidFinishLaunching(_: Notification) {
    center.delegate = self
    let onlyAsking = CommandLine.arguments.contains("--ask-permission")
    center.requestAuthorization(options: [.alert, .sound]) { granted, error in
      report(Report(authorized: granted, error: error?.localizedDescription))
      if onlyAsking { DispatchQueue.main.async { exit(granted ? 0 : 1) } }
    }
    // Asking takes as long as the person does: it stays until there is an answer.
    if !onlyAsking { Thread.detachNewThread { self.readMessages() } }
  }

  private func readMessages() {
    while let line = readLine() {
      do {
        let message = try JSONDecoder().decode(Message.self, from: Data(line.utf8))
        DispatchQueue.main.async { self.handle(message) }
      } catch {
        report(Report(error: "unreadable message: \(error)"))
      }
    }
    DispatchQueue.main.async { exit(0) }
  }

  private func handle(_ message: Message) {
    if let buttons = message.buttons {
      let actions = buttons.map { UNNotificationAction(identifier: $0.action, title: $0.title) }
      center.setNotificationCategories([
        UNNotificationCategory(identifier: category, actions: actions, intentIdentifiers: [])
      ])
    }
    if let show = message.show {
      let content = UNMutableNotificationContent()
      content.title = show.title
      content.body = show.text
      content.sound = .default
      content.categoryIdentifier = category
      // One that is already on the screen under this id is replaced.
      center.add(UNNotificationRequest(identifier: show.id, content: content, trigger: nil)) { error in
        if let error { report(Report(id: show.id, error: error.localizedDescription)) }
      }
    }
    if let ids = message.remove {
      center.removeDeliveredNotifications(withIdentifiers: ids)
    }
  }

  // Without this, nothing is shown while macOS takes the app to be in front.
  func userNotificationCenter(
    _: UNUserNotificationCenter, willPresent _: UNNotification,
    withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void
  ) {
    completionHandler([.banner, .list, .sound])
  }

  func userNotificationCenter(
    _: UNUserNotificationCenter, didReceive response: UNNotificationResponse,
    withCompletionHandler completionHandler: @escaping () -> Void
  ) {
    let pressed = response.actionIdentifier
    report(Report(
      action: pressed == UNNotificationDefaultActionIdentifier ? "open" : pressed,
      id: response.notification.request.identifier))
    completionHandler()
  }
}

let notifier = Notifier()
NSApplication.shared.delegate = notifier
NSApplication.shared.run()
