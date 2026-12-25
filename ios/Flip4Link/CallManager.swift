import AVFoundation
import CallKit
import Foundation

struct CallLogEntry: Identifiable, Hashable {
    let id = UUID()
    let number: String
    let date: Date
    let type: String      // incoming / outgoing / missed
    let duration: Int
}

/// Flip4 calls on the iPhone's native call screen through CallKit.
/// Both phones ring; whichever answers (or dials) gets the audio. The Flip4's btbridge
/// routes it; this side just says which call it answered.
final class CallManager: NSObject, ObservableObject {
    @Published private(set) var log: [CallLogEntry] = []
    /// The call on this iPhone, for the in-app call screen. iOS shows its own full-screen UI only
    /// for incoming calls; for a call the app starts, the app is expected to draw one.
    @Published private(set) var current: ActiveCall?
    struct ActiveCall {
        let id: UUID
        let number: String
        var connectedAt: Date?
        var muted = false
        var speaker = false
    }
    weak var link: BridgeLink?
    let audio = CallAudio()

    private let provider: CXProvider
    private let controller = CXCallController()
    private var flipIds: [UUID: String] = [:]       // CallKit call -> Flip4 callId
    private var outgoing: Set<UUID> = []
    private var answeredHere: Set<UUID> = []
    private var numbers: [UUID: String] = [:]       // incoming calls, for the call screen

    override init() {
        let cfg = CXProviderConfiguration()
        cfg.supportsVideo = false
        cfg.maximumCallGroups = 1
        cfg.maximumCallsPerCallGroup = 1
        cfg.supportedHandleTypes = [.phoneNumber]
        cfg.includesCallsInRecents = true
        provider = CXProvider(configuration: cfg)
        super.init()
        provider.setDelegate(self, queue: .main)   // same queue as the BLE link
    }

    func dial(_ number: String) {
        let action = CXStartCallAction(call: UUID(), handle: CXHandle(type: .phoneNumber, value: number))
        controller.request(CXTransaction(action: action)) { error in
            if let error { print("dial request failed: \(error)") }
        }
    }

    // MARK: from the Flip4

    /// CALL_STATE_EVENT {callId, number, state: RINGING|DIALING|ACTIVE|DISCONNECTED|IDLE}
    func handleCallState(_ j: [String: Any]) {
        guard let cid = j["callId"] as? String, let state = j["state"] as? String else { return }
        let number = j["number"] as? String ?? ""
        // Any call ending, on either phone, adds a log entry on the Flip4: fetch it once it's written.
        if state == "DISCONNECTED" { DispatchQueue.main.asyncAfter(deadline: .now() + 2) { self.syncLog() } }
        let uuid = flipIds.first { $0.value == cid }?.key

        switch (state, uuid) {
        case ("RINGING", nil):
            let u = UUID()
            flipIds[u] = cid
            numbers[u] = number
            let update = CXCallUpdate()
            update.remoteHandle = CXHandle(type: .phoneNumber, value: number)
            update.hasVideo = false
            // No audio session setup here: CallKit plays the system ringtone (it only vibrates when the
            // ring/silent switch is on silent). The session is configured on answer.
            provider.reportNewIncomingCall(with: u, update: update) { [weak self] error in
                if error != nil { self?.flipIds[u] = nil }   // e.g. Do Not Disturb
            }
        case ("DIALING", let u?) where outgoing.contains(u):
            provider.reportOutgoingCall(with: u, startedConnectingAt: nil)
        case ("ACTIVE", let u?):
            if current?.id == u && current?.connectedAt == nil { current?.connectedAt = Date() }
            if outgoing.contains(u) {
                audio.stopRingback()
                provider.reportOutgoingCall(with: u, connectedAt: nil)
            } else if !answeredHere.contains(u) {
                provider.reportCall(with: u, endedAt: nil, reason: .answeredElsewhere)   // the S26 took it
                forget(u)
            }
        case ("DISCONNECTED", let u?):
            provider.reportCall(with: u, endedAt: nil, reason: .remoteEnded)
            forget(u)
        default:
            break   // calls the S26 dialed, IDLE, repeats
        }
    }

    // MARK: from the call screen (through CallKit, so the system's call UI stays in step)

    func hangUp() {
        guard let c = current else { return }
        controller.request(CXTransaction(action: CXEndCallAction(call: c.id))) { [weak self] error in
            guard error != nil, let self else { return }
            // CallKit no longer knows the call: hang up on the Flip4 directly and close the screen.
            if let cid = self.flipIds[c.id] { self.link?.send(.callHangup, ["callId": cid]) }
            self.forget(c.id)
        }
    }

    func setMuted(_ muted: Bool) {
        guard let c = current else { return }
        request(CXSetMutedCallAction(call: c.id, muted: muted))
    }

    func dtmf(_ digit: String) {
        guard let c = current else { return }
        request(CXPlayDTMFCallAction(call: c.id, digits: digit, type: .singleTone))
    }

    func setSpeaker(_ on: Bool) {
        try? AVAudioSession.sharedInstance().overrideOutputAudioPort(on ? .speaker : .none)
        current?.speaker = on
    }

    private func request(_ action: CXCallAction) {
        controller.request(CXTransaction(action: action)) { error in
            if let error { print("call action failed: \(error)") }
        }
    }

    func syncLog() { link?.send(.callLogSyncReq, ["limit": 200]) }

    func handleCallLog(_ j: [String: Any]) {
        log = (j["calls"] as? [[String: Any]] ?? []).map {
            CallLogEntry(number: $0["number"] as? String ?? "",
                         date: Date(timeIntervalSince1970: ((($0["date"] as? NSNumber)?.doubleValue) ?? 0) / 1000),
                         type: $0["type"] as? String ?? "incoming",
                         duration: $0["duration"] as? Int ?? 0)
        }
    }

    /// The Flip4 link dropped: any call it carried is gone from our side.
    func linkLost() {
        for u in flipIds.keys {
            provider.reportCall(with: u, endedAt: nil, reason: .failed)
            forget(u)
        }
    }

    private func forget(_ u: UUID) {
        if outgoing.contains(u) { audio.stopRingback() }
        flipIds[u] = nil
        outgoing.remove(u)
        answeredHere.remove(u)
        numbers[u] = nil
        if current?.id == u { current = nil }
    }

    private func configureAudioSession() {
        try? AVAudioSession.sharedInstance().setCategory(.playAndRecord, mode: .voiceChat, options: [.allowBluetooth])
    }
}

extension CallManager: CXProviderDelegate {
    func providerDidReset(_ provider: CXProvider) {
        audio.stop()
        flipIds.removeAll(); outgoing.removeAll(); answeredHere.removeAll(); numbers.removeAll()
        current = nil
    }

    func provider(_ provider: CXProvider, perform action: CXStartCallAction) {
        guard let link, link.isConnected else { action.fail(); return }
        let cid = "ios-" + action.callUUID.uuidString
        flipIds[action.callUUID] = cid
        outgoing.insert(action.callUUID)
        configureAudioSession()
        link.send(.callDial, ["callId": cid, "number": action.handle.value])
        audio.startRingback()   // the Flip4 sends no ringback; heard once CallKit activates audio
        current = ActiveCall(id: action.callUUID, number: action.handle.value)
        action.fulfill()
    }

    func provider(_ provider: CXProvider, perform action: CXAnswerCallAction) {
        guard let link, let cid = flipIds[action.callUUID] else { action.fail(); return }
        answeredHere.insert(action.callUUID)
        configureAudioSession()
        link.send(.callAnswer, ["callId": cid])
        current = ActiveCall(id: action.callUUID, number: numbers[action.callUUID] ?? "")
        action.fulfill()
    }

    func provider(_ provider: CXProvider, perform action: CXEndCallAction) {
        if let cid = flipIds[action.callUUID] { link?.send(.callHangup, ["callId": cid]) }
        forget(action.callUUID)
        action.fulfill()
    }

    func provider(_ provider: CXProvider, perform action: CXSetMutedCallAction) {
        link?.send(.callMute, ["muted": action.isMuted])
        if current?.id == action.callUUID { current?.muted = action.isMuted }
        action.fulfill()
    }

    func provider(_ provider: CXProvider, perform action: CXPlayDTMFCallAction) {
        if let cid = flipIds[action.callUUID] {
            for ch in action.digits { link?.send(.callDtmf, ["callId": cid, "digit": String(ch)]) }
        }
        action.fulfill()
    }

    func provider(_ provider: CXProvider, didActivate audioSession: AVAudioSession) {
        if let link { audio.start(link) }
    }

    func provider(_ provider: CXProvider, didDeactivate audioSession: AVAudioSession) {
        audio.stop()
    }
}
