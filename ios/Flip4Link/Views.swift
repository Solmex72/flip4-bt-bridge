import SwiftUI

// MARK: Root

struct RootView: View {
    @ObservedObject var store: MessageStore
    @ObservedObject var calls: CallManager
    @ObservedObject var link: BridgeLink
    @EnvironmentObject var contacts: ContactBook
    @State private var tab = 1

    var body: some View {
        TabView(selection: $tab) {
            CallsView(calls: calls, link: link)
                .tabItem { Label("Calls", systemImage: "phone.fill") }.tag(0)
            ChatsView(store: store, link: link)
                .tabItem { Label("Chats", systemImage: "bubble.left.and.bubble.right.fill") }.tag(1)
                .badge(store.messages.filter { !$0.outgoing && !$0.read }.count)
            MenuView(link: link, store: store)
                .tabItem { Label("Menu", systemImage: "line.3.horizontal") }.tag(2)
        }
        .tint(.flipBlue)
        .overlay {
            if let c = calls.current { InCallView(calls: calls, call: c).transition(.move(edge: .bottom)) }
        }
        .animation(.easeInOut(duration: 0.25), value: calls.current != nil)
        .task { contacts.load() }
    }
}

// MARK: Shared pieces

struct Avatar: View {
    @EnvironmentObject var contacts: ContactBook
    let address: String
    var size: CGFloat = 52

    var body: some View {
        let p = contacts.person(address)
        ZStack {
            LinearGradient(colors: [Color(white: 0.66), Color(white: 0.52)], startPoint: .top, endPoint: .bottom)
            if let d = p?.photo, let img = UIImage(data: d) {
                Image(uiImage: img).resizable().scaledToFill()
            } else if let n = p?.name {
                Text(String(n.split(separator: " ").prefix(2).compactMap(\.first)).uppercased())
                    .font(.system(size: size * 0.4, weight: .medium)).foregroundStyle(.white)
            } else {
                Image(systemName: "person.fill").font(.system(size: size * 0.45)).foregroundStyle(.white)
            }
        }
        .frame(width: size, height: size)
        .clipShape(Circle())
    }
}

struct LinkBadge: View {
    @ObservedObject var link: BridgeLink
    var body: some View {
        if !link.isConnected {
            Image(systemName: "antenna.radiowaves.left.and.right.slash").foregroundStyle(.orange)
        }
    }
}

// MARK: Chats

struct ChatsView: View {
    @ObservedObject var store: MessageStore
    @ObservedObject var link: BridgeLink
    @EnvironmentObject var contacts: ContactBook
    @State private var search = ""
    @State private var composing = false
    @State private var path: [String] = []

    private var threads: [SmsThread] {
        guard !search.isEmpty else { return store.threads }
        return store.threads.filter {
            contacts.name($0.address).localizedCaseInsensitiveContains(search)
                || $0.address.contains(search) || $0.last.body.localizedCaseInsensitiveContains(search)
        }
    }

    var body: some View {
        NavigationStack(path: $path) {
            List(threads) { t in
                NavigationLink(value: t.key) { ChatRow(thread: t) }
                    .swipeActions(edge: .trailing) {
                        Button(role: .destructive) { store.deleteThread(t.key) } label: { Label("Delete", systemImage: "trash") }
                    }
            }
            .listStyle(.plain)
            .searchable(text: $search, placement: .navigationBarDrawer(displayMode: .always))
            .overlay {
                if store.threads.isEmpty {
                    ContentUnavailableView("No Chats", systemImage: "bubble.left.and.bubble.right",
                                           description: Text(link.isConnected ? "Pull down to sync with the Flip4." : link.state.rawValue))
                }
            }
            .refreshable { store.sync() }
            .navigationTitle("Chats")
            .navigationBarTitleDisplayMode(.inline)
            .navigationDestination(for: String.self) { ThreadView(store: store, link: link, key: $0) }
            .toolbar {
                ToolbarItem(placement: .topBarLeading) { LinkBadge(link: link) }
                ToolbarItem(placement: .topBarTrailing) {
                    Button { composing = true } label: { Image(systemName: "square.and.pencil") }
                }
            }
            .sheet(isPresented: $composing) {
                ComposeView(store: store, link: link) { path = [MessageStore.key($0)] }.environmentObject(contacts)
            }
        }
    }
}

struct ChatRow: View {
    @EnvironmentObject var contacts: ContactBook
    let thread: SmsThread

    var body: some View {
        let unread = thread.unread > 0
        HStack(spacing: 12) {
            Avatar(address: thread.address)
            VStack(alignment: .leading, spacing: 3) {
                HStack(alignment: .firstTextBaseline) {
                    Text(contacts.name(thread.address)).font(.body.weight(unread ? .semibold : .regular)).lineLimit(1)
                    Spacer()
                    Text(shortTime(thread.last.date)).font(.subheadline)
                        .foregroundStyle(unread ? Color.flipBlue : Color.secondary)
                }
                HStack(alignment: .top) {
                    Text((thread.last.outgoing ? "You: " : "") + thread.last.body)
                        .font(.subheadline).foregroundStyle(.secondary).lineLimit(2)
                    Spacer(minLength: 8)
                    if unread { Circle().fill(Color.flipBlue).frame(width: 10, height: 10).padding(.top, 4) }
                }
            }
        }
        .padding(.vertical, 4)
    }
}

struct ThreadView: View {
    @ObservedObject var store: MessageStore
    @ObservedObject var link: BridgeLink
    @EnvironmentObject var contacts: ContactBook
    let key: String
    @State private var draft = ""

    var body: some View {
        let thread = store.thread(key)
        let msgs = thread?.messages ?? []
        let address = thread?.address ?? key
        let lastSent = msgs.last(where: \.outgoing)?.id
        ScrollViewReader { proxy in
            ScrollView {
                LazyVStack(spacing: 4) {
                    ForEach(Array(msgs.enumerated()), id: \.element.id) { i, m in
                        if i == 0 || m.date.timeIntervalSince(msgs[i - 1].date) > 3600 {
                            Text(stamp(m.date)).font(.caption).foregroundStyle(.secondary).padding(.top, 12).padding(.bottom, 4)
                        }
                        Bubble(sms: m, showSent: m.id == lastSent) { store.deleteMessage(m.id) }.id(m.id)
                    }
                }
                .padding(.horizontal, 12).padding(.vertical, 8)
            }
            .defaultScrollAnchor(.bottom)
            .scrollDismissesKeyboard(.interactively)
            .onChange(of: msgs.count) {
                if let id = msgs.last?.id { withAnimation { proxy.scrollTo(id, anchor: .bottom) } }
            }
        }
        .safeAreaInset(edge: .bottom) { composer(address) }
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .principal) {
                VStack(spacing: 2) {
                    Avatar(address: address, size: 30)
                    Text(contacts.name(address)).font(.caption.weight(.semibold))
                }
            }
            ToolbarItem(placement: .topBarTrailing) {
                Button { AppModel.shared.calls.dial(address) } label: { Image(systemName: "phone.fill") }
                    .disabled(!link.isConnected)
            }
        }
        .toolbar(.hidden, for: .tabBar)
        .onAppear { store.markRead(key) }
        .onChange(of: thread?.unread) { store.markRead(key) }
    }

    private func composer(_ address: String) -> some View {
        let empty = draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        return HStack(alignment: .bottom, spacing: 8) {
            TextField("Text Message", text: $draft, axis: .vertical)
                .lineLimit(1...5)
                .padding(.horizontal, 14).padding(.vertical, 8)
                .overlay(RoundedRectangle(cornerRadius: 18, style: .continuous).strokeBorder(Color(.systemGray4)))
            Button {
                store.send(to: address, body: draft)
                draft = ""
            } label: {
                Image(systemName: "arrow.up.circle.fill").font(.system(size: 32))
            }
            .tint(.flipBlue)
            .disabled(empty || !link.isConnected)
        }
        .padding(.horizontal, 12).padding(.vertical, 8)
        .background(.bar)
    }

    private func stamp(_ d: Date) -> String {
        Calendar.current.isDateInToday(d) ? "Today " + d.formatted(date: .omitted, time: .shortened)
            : d.formatted(.dateTime.weekday(.abbreviated).month(.abbreviated).day().hour().minute())
    }
}

struct Bubble: View {
    let sms: Sms
    var showSent = false
    var onDelete: () -> Void = {}

    var body: some View {
        VStack(alignment: sms.outgoing ? .trailing : .leading, spacing: 2) {
            Text(sms.body)
                .padding(.horizontal, 14).padding(.vertical, 9)
                .background(sms.outgoing ? Color.flipBlue : Color(.systemGray5),
                            in: RoundedRectangle(cornerRadius: 18, style: .continuous))
                .foregroundStyle(sms.outgoing ? Color.white : Color.primary)
                .contextMenu {
                    Button { UIPasteboard.general.string = sms.body } label: { Label("Copy", systemImage: "doc.on.doc") }
                    Button(role: .destructive, action: onDelete) { Label("Delete", systemImage: "trash") }
                }
            if sms.failed {
                Label("Not Delivered", systemImage: "exclamationmark.circle").font(.caption2).foregroundStyle(.red)
            } else if sms.pending {
                Text("Sending…").font(.caption2).foregroundStyle(.secondary)
            } else if showSent {
                Text("Sent").font(.caption2).foregroundStyle(.secondary)
            }
        }
        .frame(maxWidth: .infinity, alignment: sms.outgoing ? .trailing : .leading)
        .padding(sms.outgoing ? .leading : .trailing, 50)
    }
}

/// New message: type a name or number in To: and pick from your contacts, or scroll through them.
struct ComposeView: View {
    @ObservedObject var store: MessageStore
    @ObservedObject var link: BridgeLink
    @EnvironmentObject var contacts: ContactBook
    var onSent: (String) -> Void = { _ in }
    @Environment(\.dismiss) private var dismiss
    @State private var query = ""
    @State private var recipient: String?
    @State private var text = ""
    @FocusState private var focus: Field?
    enum Field { case to, body }

    private var to: String { recipient ?? query.trimmingCharacters(in: .whitespaces) }

    private var matches: [ContactBook.Entry] {
        let q = query.trimmingCharacters(in: .whitespaces)
        guard !q.isEmpty else { return contacts.entries }
        let digits = q.filter(\.isNumber)
        return contacts.entries.filter {
            $0.name.localizedCaseInsensitiveContains(q) || (!digits.isEmpty && $0.number.filter(\.isNumber).contains(digits))
        }
    }

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                HStack(spacing: 8) {
                    Text("To:").foregroundStyle(.secondary)
                    if let r = recipient {
                        Button { recipient = nil; focus = .to } label: {
                            Text(contacts.name(r)).padding(.horizontal, 10).padding(.vertical, 4)
                                .background(Color.flipBlue.opacity(0.15), in: Capsule())
                        }
                        Spacer()
                    } else {
                        TextField("Name or number", text: $query)
                            .focused($focus, equals: .to).autocorrectionDisabled().textInputAutocapitalization(.never)
                    }
                }
                .padding(.horizontal).padding(.vertical, 10)
                Divider()
                if recipient == nil {
                    List {
                        if !contacts.allowed {
                            Text("Allow Contacts for Flip4 in Settings to pick from your contacts.").font(.footnote).foregroundStyle(.secondary)
                        }
                        ForEach(matches) { e in
                            Button { recipient = e.number; query = ""; focus = .body } label: {
                                HStack(spacing: 12) {
                                    Avatar(address: e.number, size: 36)
                                    VStack(alignment: .leading, spacing: 1) {
                                        Text(e.name).foregroundStyle(Color.primary)
                                        Text("\(e.label)  \(formatNumber(e.number))").font(.caption).foregroundStyle(.secondary)
                                    }
                                }
                            }
                        }
                    }
                    .listStyle(.plain)
                } else {
                    Spacer()
                }
                HStack(alignment: .bottom, spacing: 8) {
                    TextField("Text Message", text: $text, axis: .vertical)
                        .lineLimit(1...5).focused($focus, equals: .body)
                        .padding(.horizontal, 14).padding(.vertical, 8)
                        .overlay(RoundedRectangle(cornerRadius: 18, style: .continuous).strokeBorder(Color(.systemGray4)))
                    Button {
                        let addr = to
                        store.send(to: addr, body: text)
                        dismiss()
                        onSent(addr)
                    } label: { Image(systemName: "arrow.up.circle.fill").font(.system(size: 32)) }
                    .disabled(to.filter(\.isNumber).isEmpty || text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || !link.isConnected)
                }
                .padding(.horizontal, 12).padding(.vertical, 8)
                .background(.bar)
            }
            .navigationTitle("New Message")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } } }
            .onAppear { focus = .to }
        }
        .tint(.flipBlue)
    }
}

// MARK: Calls

struct CallsView: View {
    @ObservedObject var calls: CallManager
    @ObservedObject var link: BridgeLink
    @EnvironmentObject var contacts: ContactBook
    @State private var missedOnly = false
    @State private var dialing = false

    var body: some View {
        NavigationStack {
            List(calls.log.filter { !missedOnly || $0.type == "missed" }) { c in
                Button { calls.dial(c.number) } label: { CallRow(entry: c) }
            }
            .listStyle(.plain)
            .refreshable { calls.syncLog() }
            .overlay {
                if calls.log.isEmpty { ContentUnavailableView("No Recent Calls", systemImage: "phone") }
            }
            .navigationTitle("Calls")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .principal) {
                    Picker("Calls", selection: $missedOnly) {
                        Text("All").tag(false)
                        Text("Missed").tag(true)
                    }
                    .pickerStyle(.segmented).frame(width: 190)
                }
                ToolbarItem(placement: .topBarLeading) { LinkBadge(link: link) }
                ToolbarItem(placement: .topBarTrailing) {
                    Button { dialing = true } label: { Image(systemName: "circle.grid.3x3.fill") }
                }
            }
            .fullScreenCover(isPresented: $dialing) { DialerView(calls: calls, link: link).environmentObject(contacts) }
        }
    }
}

struct CallRow: View {
    @EnvironmentObject var contacts: ContactBook
    let entry: CallLogEntry

    var body: some View {
        let missed = entry.type == "missed"
        HStack(spacing: 12) {
            Avatar(address: entry.number, size: 44)
            VStack(alignment: .leading, spacing: 2) {
                Text(contacts.name(entry.number)).foregroundStyle(missed ? Color.red : Color.primary).lineLimit(1)
                Label(entry.type.capitalized,
                      systemImage: entry.type == "outgoing" ? "phone.arrow.up.right" : "phone.arrow.down.left")
                    .font(.subheadline).foregroundStyle(.secondary)
            }
            Spacer()
            Text(shortTime(entry.date)).font(.subheadline).foregroundStyle(.secondary)
        }
    }
}

struct DialerView: View {
    @ObservedObject var calls: CallManager
    @ObservedObject var link: BridgeLink
    @EnvironmentObject var contacts: ContactBook
    @Environment(\.dismiss) private var dismiss
    @State private var number = ""
    private let keys = ["1", "2", "3", "4", "5", "6", "7", "8", "9", "*", "0", "#"]
    private let letters = ["2": "ABC", "3": "DEF", "4": "GHI", "5": "JKL", "6": "MNO",
                           "7": "PQRS", "8": "TUV", "9": "WXYZ", "0": "+"]

    var body: some View {
        VStack(spacing: 0) {
            HStack {
                if !link.isConnected { Text(link.state.rawValue).font(.footnote).foregroundStyle(.orange) }
                Spacer()
                Button("Cancel") { dismiss() }
            }
            .padding()
            Spacer()
            VStack(spacing: 6) {
                Text(number.isEmpty ? " " : formatNumber(number))
                    .font(.system(size: 38, weight: .medium)).lineLimit(1).minimumScaleFactor(0.4)
                Text(contacts.person(number)?.name ?? " ").foregroundStyle(.secondary)
            }
            .padding(.horizontal, 30)
            Spacer()
            LazyVGrid(columns: Array(repeating: GridItem(.fixed(80), spacing: 26), count: 3), spacing: 16) {
                ForEach(keys, id: \.self) { k in
                    Button { number += k } label: {
                        VStack(spacing: 0) {
                            Text(k).font(.system(size: 34))
                            if let l = letters[k] { Text(l).font(.system(size: 10, weight: .bold)).tracking(2) }
                        }
                        .frame(width: 80, height: 80)
                        .background(Circle().fill(Color(.systemGray5)))
                    }
                    .buttonStyle(.plain)
                }
            }
            HStack(spacing: 26) {
                Color.clear.frame(width: 80, height: 80)
                Button { calls.dial(number); dismiss() } label: {
                    Image(systemName: "phone.fill").font(.system(size: 30)).foregroundStyle(.white)
                        .frame(width: 80, height: 80).background(Circle().fill(Color.green))
                }
                .disabled(number.isEmpty || !link.isConnected)
                Button { number.removeLast() } label: {
                    Image(systemName: "delete.left.fill").font(.system(size: 24)).foregroundStyle(Color(.systemGray))
                        .frame(width: 80, height: 80)
                }
                .opacity(number.isEmpty ? 0 : 1).disabled(number.isEmpty)
            }
            .padding(.top, 16).padding(.bottom, 40)
        }
        .tint(.flipBlue)
    }
}

/// Our own call screen: iOS gives an app-started call only the green pill, not a full screen.
struct InCallView: View {
    @ObservedObject var calls: CallManager
    @EnvironmentObject var contacts: ContactBook
    let call: CallManager.ActiveCall
    @State private var keypad = false
    @State private var typed = ""
    private let keys = ["1", "2", "3", "4", "5", "6", "7", "8", "9", "*", "0", "#"]

    var body: some View {
        VStack(spacing: 0) {
            VStack(spacing: 10) {
                if keypad {
                    Text(contacts.name(call.number)).font(.title3.weight(.semibold))
                    Text(typed.isEmpty ? " " : typed).font(.largeTitle).lineLimit(1).truncationMode(.head)
                } else {
                    Avatar(address: call.number, size: 96)
                    Text(contacts.name(call.number)).font(.largeTitle.weight(.semibold))
                        .lineLimit(1).minimumScaleFactor(0.5)
                    Group {
                        if let t = call.connectedAt {
                            TimelineView(.periodic(from: .now, by: 1)) { ctx in
                                let s = max(0, Int(ctx.date.timeIntervalSince(t)))
                                VStack(spacing: 4) {
                                    Text(String(format: "%d:%02d", s / 60, s % 60)).monospacedDigit()
                                    // ponytail: diag for the BLE audio bring-up; drop once iPhone audio is proven.
                                    Text("Flip4 audio \(calls.audio.rxFrames), \(calls.audio.running ? "playing" : "stopped")")
                                        .font(.caption2).monospacedDigit()
                                }
                            }
                        } else {
                            Text("Calling…")
                        }
                    }
                    .font(.title3).foregroundStyle(.secondary)
                }
            }
            .padding(.horizontal, 24).padding(.top, 50)
            Spacer()
            if keypad {
                LazyVGrid(columns: Array(repeating: GridItem(.fixed(76), spacing: 26), count: 3), spacing: 16) {
                    ForEach(keys, id: \.self) { k in
                        Button { typed += k; calls.dtmf(k) } label: {
                            Text(k).font(.system(size: 34)).frame(width: 76, height: 76)
                                .background(Circle().fill(Color.white.opacity(0.15)))
                        }
                        .buttonStyle(.plain)
                    }
                }
            } else {
                HStack(spacing: 30) {
                    control("Mute", "mic.slash.fill", on: call.muted) { calls.setMuted(!call.muted) }
                    control("Keypad", "circle.grid.3x3.fill", on: false) { keypad = true }
                    control("Speaker", "speaker.wave.2.fill", on: call.speaker) { calls.setSpeaker(!call.speaker) }
                }
            }
            Spacer()
            HStack(spacing: 30) {
                Color.clear.frame(width: 76, height: 76)
                Button { calls.hangUp() } label: {
                    Image(systemName: "phone.down.fill").font(.system(size: 30)).foregroundStyle(.white)
                        .frame(width: 76, height: 76).background(Circle().fill(Color.red))
                }
                Button("Hide") { keypad = false }.font(.body).frame(width: 76, height: 76)
                    .opacity(keypad ? 1 : 0).disabled(!keypad)
            }
            .padding(.bottom, 40)
        }
        .foregroundStyle(.white)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(LinearGradient(colors: [Color(white: 0.24), Color(white: 0.06)], startPoint: .top, endPoint: .bottom)
            .ignoresSafeArea())
        .environment(\.colorScheme, .dark)
    }

    private func control(_ title: String, _ icon: String, on: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            VStack(spacing: 8) {
                Image(systemName: icon).font(.system(size: 28))
                    .foregroundStyle(on ? Color.black : Color.white)
                    .frame(width: 76, height: 76)
                    .background(Circle().fill(on ? Color.white : Color.white.opacity(0.15)))
                Text(title).font(.footnote)
            }
        }
        .buttonStyle(.plain)
    }
}

// MARK: Menu

struct MenuView: View {
    @ObservedObject var link: BridgeLink
    @ObservedObject var store: MessageStore
    @State private var confirmForget = false

    var body: some View {
        NavigationStack {
            List {
                Section {
                    HStack(spacing: 14) {
                        Image(systemName: "candybarphone").font(.system(size: 26, weight: .semibold)).foregroundStyle(.white)
                            .frame(width: 54, height: 54)
                            .background(LinearGradient(colors: [Color(red: 0.3, green: 0.8, blue: 0.3), Color(red: 0, green: 0.55, blue: 0)],
                                                       startPoint: .top, endPoint: .bottom),
                                        in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                        VStack(alignment: .leading, spacing: 2) {
                            Text("Flip4").font(.title2.bold())
                            Text(value("operator") ?? "TCL Flip 4").foregroundStyle(.secondary)
                        }
                        Spacer()
                        Label(link.isConnected ? "Active" : "Offline", systemImage: "circle.fill")
                            .font(.subheadline).labelStyle(.titleAndIcon)
                            .foregroundStyle(link.isConnected ? Color.green : Color.orange)
                            .padding(.horizontal, 10).padding(.vertical, 5)
                            .background(Color(.tertiarySystemFill), in: Capsule())
                    }
                    .padding(.vertical, 6)
                }
                Section("Flip4 Phone") {
                    LabeledContent("Bluetooth", value: link.state.rawValue)
                    if let v = value("signal") { LabeledContent("Signal", value: v) }
                    if let v = value("voiceConnected") { LabeledContent("Voice", value: v) }
                    if let v = value("dataConnected") { LabeledContent("Data", value: v) }
                    if let v = value("iccPresent") { LabeledContent("SIM", value: v) }
                    Button { link.reconnect() } label: { Label("Reconnect", systemImage: "arrow.clockwise") }
                        .disabled(link.state == .off || link.state == .unauthorized)
                }
                Section {
                    Button { store.sync() } label: { Label("Sync Messages Now", systemImage: "arrow.triangle.2.circlepath") }
                        .disabled(!link.isConnected)
                }
                Section {
                    Label("On the Flip4, open Flip4 Bridge and press Pair iPhone. Then open this app within 2 minutes and tap Pair when iOS asks.",
                          systemImage: "lock.shield")
                        .font(.subheadline)
                } header: { Text("Pairing") }
                Section {
                    Button("Forget This Flip4", role: .destructive) { confirmForget = true }
                }
            }
            .listStyle(.insetGrouped)
            .navigationTitle("Menu")
            .confirmationDialog("Forget this Flip4?", isPresented: $confirmForget, titleVisibility: .visible) {
                Button("Forget", role: .destructive) { link.forget() }
            } message: { Text("You'll need to pair again from the Flip4's menu.") }
        }
    }

    /// The Flip4's status values, in words. Missing ones are left out.
    private func value(_ k: String) -> String? {
        guard let v = link.status[k], !v.isEmpty, v != "<null>" else { return nil }
        switch k {
        case "voiceConnected", "dataConnected": return v == "1" ? "Connected" : "Not connected"
        case "iccPresent": return v == "1" ? "Inserted" : "Missing"
        default: return v
        }
    }
}
