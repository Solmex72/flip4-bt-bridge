import Foundation
import UserNotifications

struct Sms: Codable, Identifiable, Hashable {
    var id: String          // "f<flip4 id>" once the Flip4 knows it, "l-<uuid>" while we're sending
    var address: String
    var body: String
    var date: Date
    var outgoing: Bool
    var read: Bool = true
    var pending: Bool = false
    var failed: Bool = false
}

struct SmsThread: Identifiable, Hashable {
    var id: String { key }
    let key: String
    let address: String
    let messages: [Sms]
    var last: Sms { messages[messages.count - 1] }
    var unread: Int { messages.filter { !$0.outgoing && !$0.read }.count }
}

/// Messages live on the Flip4 (its SIM). This is a local mirror: synced on connect,
/// appended on SMS_INCOMING, persisted so the app opens instantly and works offline.
final class MessageStore: ObservableObject {
    @Published private(set) var messages: [Sms] = [] {
        didSet { updateBadge() }   // every unread change (incoming, sync, read, delete) lands here
    }
    weak var link: BridgeLink?

    var unreadCount: Int { messages.filter { !$0.outgoing && !$0.read }.count }
    private var badge = -1

    private let file = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        .appendingPathComponent("messages.json")

    /// Deleting only hides messages on this iPhone (the Flip4 keeps them, like the Android app).
    /// A thread is hidden up to when it was deleted, so a sync can't bring it back but new texts
    /// still show; single messages are hidden by id.
    private var deletedThreads = UserDefaults.standard.dictionary(forKey: "flip4.deletedThreads") as? [String: Double] ?? [:]
    private var deletedIds = Set(UserDefaults.standard.stringArray(forKey: "flip4.deletedIds") ?? [])

    init() {
        if let d = try? Data(contentsOf: file), let m = try? JSONDecoder().decode([Sms].self, from: d) {
            messages = m
        }
        updateBadge()   // didSet doesn't run inside init
    }

    var threads: [SmsThread] {
        Dictionary(grouping: messages, by: { Self.key($0.address) })
            .map { group in
                SmsThread(key: group.key, address: group.value[0].address,
                          messages: group.value.sorted { a, b in a.date < b.date })
            }
            .sorted { $0.last.date > $1.last.date }
    }

    func thread(_ key: String) -> SmsThread? { threads.first { $0.key == key } }

    /// Same person whether the number comes as +1 555..., (555)... or 555....
    static func key(_ address: String) -> String {
        let digits = address.filter(\.isNumber)
        return digits.count >= 10 ? String(digits.suffix(10)) : (digits.isEmpty ? address : digits)
    }

    // MARK: from the Flip4

    func handleSync(_ json: [String: Any]) {
        let synced = (json["messages"] as? [[String: Any]] ?? []).compactMap(Self.parse).filter { !hidden($0) }
        var byId = Dictionary(messages.map { ($0.id, $0) }, uniquingKeysWith: { a, _ in a })
        for var m in synced {
            if let old = byId[m.id] { m.read = old.read || m.outgoing }   // keep local read state
            byId[m.id] = m
            // The Flip4 copy of a message we sent replaces our local placeholder.
            if m.outgoing, let local = byId.values.first(where: {
                $0.id.hasPrefix("l-") && !$0.failed && $0.body == m.body && Self.key($0.address) == Self.key(m.address)
            }) {
                byId[local.id] = nil
            }
        }
        messages = Array(byId.values)
        save()
    }

    func handleIncoming(_ json: [String: Any]) {
        guard var m = Self.parse(json), !hidden(m), !messages.contains(where: { $0.id == m.id }) else { return }
        m.read = m.outgoing
        messages.append(m)
        save()
        if !m.outgoing { notify(m) }
    }

    func handleSendResult(_ json: [String: Any]) {
        guard let rid = json["requestId"] as? String, let i = messages.firstIndex(where: { $0.id == rid }) else { return }
        messages[i].pending = false
        messages[i].failed = !(json["success"] as? Bool ?? false)
        save()
    }

    // MARK: from the user

    func send(to address: String, body: String) {
        let rid = "l-" + UUID().uuidString
        let connected = link?.isConnected ?? false
        messages.append(Sms(id: rid, address: address, body: body, date: Date(), outgoing: true,
                            pending: connected, failed: !connected))
        save()
        link?.send(.smsSend, ["requestId": rid, "address": address, "body": body])
    }

    func deleteThread(_ key: String) {
        messages.removeAll { Self.key($0.address) == key }
        deletedThreads[key] = Date().timeIntervalSince1970
        UserDefaults.standard.set(deletedThreads, forKey: "flip4.deletedThreads")
        save()
    }

    func deleteMessage(_ id: String) {
        messages.removeAll { $0.id == id }
        deletedIds.insert(id)   // ponytail: grows by one id per deleted message; fine at SMS volumes
        UserDefaults.standard.set(Array(deletedIds), forKey: "flip4.deletedIds")
        save()
    }

    private func hidden(_ m: Sms) -> Bool {
        if deletedIds.contains(m.id) { return true }
        guard let t = deletedThreads[Self.key(m.address)] else { return false }
        return m.date.timeIntervalSince1970 <= t
    }

    /// Pulls the Flip4's messages again: picks up texts sent from the S26 meanwhile.
    func sync() { link?.send(.smsSyncReq, ["limit": 500]) }

    func markRead(_ key: String) {
        var changed = false
        var address: String?
        for i in messages.indices where Self.key(messages[i].address) == key && !messages[i].read {
            messages[i].read = true
            address = messages[i].address
            changed = true
        }
        guard changed, let a = address else { return }
        save()
        link?.send(.smsMarkRead, ["address": a])
    }

    // MARK: helpers

    /// smsToJson in flip4-agent.js: {id, address, body, date (ms), type: 1 received / 2 sent}
    private static func parse(_ j: [String: Any]) -> Sms? {
        guard let id = j["id"], let address = j["address"] as? String else { return nil }
        let ms = (j["date"] as? NSNumber)?.doubleValue ?? Date().timeIntervalSince1970 * 1000
        return Sms(id: "f\(id)", address: address, body: j["body"] as? String ?? "",
                   date: Date(timeIntervalSince1970: ms / 1000), outgoing: (j["type"] as? Int) == 2)
    }

    private func save() {
        try? FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
        try? JSONEncoder().encode(messages).write(to: file, options: .atomic)
    }

    private func notify(_ m: Sms) {
        let c = UNMutableNotificationContent()
        c.title = m.address
        c.body = m.body
        c.sound = .default
        c.threadIdentifier = Self.key(m.address)
        c.badge = NSNumber(value: unreadCount)
        UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: m.id, content: c, trigger: nil))
    }

    /// Home-screen icon badge = unread texts; only talks to iOS when the number changes.
    private func updateBadge() {
        let n = unreadCount
        guard n != badge else { return }
        badge = n
        UNUserNotificationCenter.current().setBadgeCount(n) { _ in }
    }
}
