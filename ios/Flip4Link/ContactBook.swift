import Contacts
import SwiftUI

extension Color {
    /// Our Android apps' accent (0x2F6FD6).
    static let flipBlue = Color(red: 0x2F / 255, green: 0x6F / 255, blue: 0xD6 / 255)
}

/// iPhone contacts by phone number, so chats and calls show names and photos.
final class ContactBook: ObservableObject {
    struct Person { let name: String; let photo: Data? }
    struct Entry: Identifiable { let id = UUID(); let name: String; let number: String; let label: String }
    @Published private(set) var byKey: [String: Person] = [:]
    @Published private(set) var entries: [Entry] = []      // every number, for picking a recipient
    @Published private(set) var allowed = true

    func load() {
        let store = CNContactStore()
        store.requestAccess(for: .contacts) { ok, _ in
            guard ok else { DispatchQueue.main.async { self.allowed = false }; return }
            DispatchQueue.global(qos: .userInitiated).async {
                var map: [String: Person] = [:]
                var list: [Entry] = []
                let keys = [CNContactGivenNameKey, CNContactFamilyNameKey, CNContactOrganizationNameKey,
                            CNContactPhoneNumbersKey, CNContactThumbnailImageDataKey] as [CNKeyDescriptor]
                try? store.enumerateContacts(with: CNContactFetchRequest(keysToFetch: keys)) { c, _ in
                    let full = [c.givenName, c.familyName].filter { !$0.isEmpty }.joined(separator: " ")
                    let name = full.isEmpty ? c.organizationName : full
                    guard !name.isEmpty else { return }
                    for p in c.phoneNumbers {
                        map[MessageStore.key(p.value.stringValue)] = Person(name: name, photo: c.thumbnailImageData)
                        list.append(Entry(name: name, number: p.value.stringValue,
                                          label: p.label.map { CNLabeledValue<CNPhoneNumber>.localizedString(forLabel: $0) } ?? "phone"))
                    }
                }
                list.sort { $0.name.localizedCaseInsensitiveCompare($1.name) == .orderedAscending }
                DispatchQueue.main.async { self.byKey = map; self.entries = list }
            }
        }
    }

    func person(_ address: String) -> Person? { byKey[MessageStore.key(address)] }
    func name(_ address: String) -> String { person(address)?.name ?? formatNumber(address) }
}

/// "+15551234567" -> "(555) 123-4567"; short codes and anything else stay as they are.
func formatNumber(_ s: String) -> String {
    var d = s.filter(\.isNumber)
    if d.count == 11 && d.hasPrefix("1") { d.removeFirst() }
    guard d.count == 10 else { return s }
    let a = Array(d)
    return "(\(String(a[0..<3]))) \(String(a[3..<6]))-\(String(a[6..<10]))"
}

/// "Now", "10:56 PM", "Yesterday", "Monday", or a date, like the Phone and Messages lists.
func shortTime(_ d: Date) -> String {
    let cal = Calendar.current
    if abs(d.timeIntervalSinceNow) < 60 { return "Now" }
    if cal.isDateInToday(d) { return d.formatted(date: .omitted, time: .shortened) }
    if cal.isDateInYesterday(d) { return "Yesterday" }
    if let days = cal.dateComponents([.day], from: d, to: Date()).day, days < 7 {
        return d.formatted(.dateTime.weekday(.wide))
    }
    return d.formatted(date: .numeric, time: .omitted)
}
