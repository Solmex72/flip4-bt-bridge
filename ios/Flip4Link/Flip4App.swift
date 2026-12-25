import SwiftUI
import UserNotifications

/// Wires the one BLE link to the three things the Android side split into apps:
/// link status (s26-link), messages (s26-messages), calls (s26-phone).
final class AppModel {
    static let shared = AppModel()
    let link = BridgeLink()
    let messages = MessageStore()
    let calls = CallManager()
    let contacts = ContactBook()

    private init() {
        messages.link = link
        calls.link = link
        link.onControlFrame = { [self] f in
            switch f.packetType {
            case .smsSyncResp: messages.handleSync(f.json)
            case .smsIncoming: messages.handleIncoming(f.json)
            case .smsSendResult: messages.handleSendResult(f.json)
            case .callStateEvent: calls.handleCallState(f.json)
            case .callLogSyncResp: calls.handleCallLog(f.json)
            case .ping: link.send(.pong)
            default: break
            }
        }
        link.onAudioFrame = { [self] f in calls.audio.playDownlink(f) }
        link.onConnected = { [self] in
            link.send(.hello, ["client": "iPhone"])
            messages.sync()
            calls.syncLog()
        }
        link.onDisconnected = { [self] in calls.linkLost() }
    }
}

/// Shows message banners while the app is open, too.
final class NotificationDelegate: NSObject, UNUserNotificationCenterDelegate {
    func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification,
                                withCompletionHandler done: @escaping (UNNotificationPresentationOptions) -> Void) {
        done([.banner, .sound, .list])
    }
}

@main
struct Flip4App: App {
    private let model = AppModel.shared
    private let notificationDelegate = NotificationDelegate()
    @Environment(\.scenePhase) private var scenePhase

    init() {
        let center = UNUserNotificationCenter.current()
        center.delegate = notificationDelegate
        center.requestAuthorization(options: [.alert, .sound, .badge]) { _, _ in }
    }

    var body: some Scene {
        WindowGroup {
            RootView(store: model.messages, calls: model.calls, link: model.link)
                .environmentObject(model.contacts)
            .onChange(of: scenePhase) { _, phase in
                if phase == .active { model.messages.sync(); model.calls.syncLog() }   // catch up on what the S26 did
            }
        }
    }
}
