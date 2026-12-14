// Уведомления macOS от имени «Видеоняни». Лежит внутри Видеоняня.app/Contents/Helpers/Notify.app.
// Запуск: notify <заголовок> <текст> [sound]. Нажатие на уведомление: macOS запускает помощник
// без аргументов и сообщает о нажатии — помощник открывает основное приложение и выходит.
// Способ NSUserNotification: новый (UserNotifications) macOS не разрешает приложениям без подписи разработчика Apple.
import AppKit

final class Delegate: NSObject, NSUserNotificationCenterDelegate {
    func userNotificationCenter(_ c: NSUserNotificationCenter, shouldPresent n: NSUserNotification) -> Bool { true }
    func userNotificationCenter(_ c: NSUserNotificationCenter, didActivate n: NSUserNotification) {
        c.removeDeliveredNotification(n)
        openMainApp()
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { exit(0) }
    }
}

/// …/Видеоняня.app/Contents/Helpers/Notify.app → …/Видеоняня.app
func openMainApp() {
    let main = Bundle.main.bundleURL.deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
    if main.pathExtension == "app" { NSWorkspace.shared.open(main) }
}

let center = NSUserNotificationCenter.default
let delegate = Delegate()
center.delegate = delegate
let args = CommandLine.arguments

if args.count >= 3 {
    let n = NSUserNotification()
    n.title = args[1]; n.informativeText = args[2]
    if args.count >= 4 && args[3] == "sound" { n.soundName = NSUserNotificationDefaultSoundName }
    center.deliver(n)
    DispatchQueue.main.asyncAfter(deadline: .now() + 1) { exit(0) }
} else {
    // запущен нажатием на уведомление: о нажатии сообщат делегату; если не сообщили — просто открыть приложение
    DispatchQueue.main.asyncAfter(deadline: .now() + 3) { openMainApp(); exit(0) }
}
NSApplication.shared.setActivationPolicy(.prohibited)
NSApplication.shared.run()
