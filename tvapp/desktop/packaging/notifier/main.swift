// Уведомления macOS от имени «Видеоняни» (UNUserNotificationCenter). Лежит внутри Видеоняня.app/Contents/Helpers.
// Запуск: notify <заголовок> <текст> [sound]. По нажатию на уведомление macOS запускает помощник без аргументов —
// он открывает основное приложение и выходит.
import AppKit
import UserNotifications

final class Delegate: NSObject, UNUserNotificationCenterDelegate {
    func userNotificationCenter(_ c: UNUserNotificationCenter, willPresent n: UNNotification,
                                withCompletionHandler done: @escaping (UNNotificationPresentationOptions) -> Void) {
        done([.banner, .list, .sound])
    }
    func userNotificationCenter(_ c: UNUserNotificationCenter, didReceive r: UNNotificationResponse,
                                withCompletionHandler done: @escaping () -> Void) {
        openMainApp(); done()
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { exit(0) }
    }
}

/// …/Видеоняня.app/Contents/Helpers/Notify.app → …/Видеоняня.app
func openMainApp() {
    let main = Bundle.main.bundleURL.deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
    if main.pathExtension == "app" { NSWorkspace.shared.open(main) }
}

let center = UNUserNotificationCenter.current()
let delegate = Delegate()
center.delegate = delegate
let args = CommandLine.arguments

if args.count >= 3 {
    center.requestAuthorization(options: [.alert, .sound]) { ok, _ in
        guard ok else { exit(2) }
        let c = UNMutableNotificationContent()
        c.title = args[1]; c.body = args[2]
        if args.count >= 4 && args[3] == "sound" { c.sound = .default }
        center.add(UNNotificationRequest(identifier: UUID().uuidString, content: c, trigger: nil)) { _ in exit(0) }
    }
    DispatchQueue.main.asyncAfter(deadline: .now() + 30) { exit(1) }   // не висеть, если macOS не отвечает
} else {
    // запущен нажатием на уведомление: ответ придёт делегату; если его нет — просто открыть приложение
    DispatchQueue.main.asyncAfter(deadline: .now() + 3) { openMainApp(); exit(0) }
}
NSApplication.shared.setActivationPolicy(.prohibited)
NSApplication.shared.run()
