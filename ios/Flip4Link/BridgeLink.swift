import CoreBluetooth
import Foundation

/// The BLE link to the Flip4: btbridge's GATT service with two byte-stream characteristics.
/// Control splices to the Flip4 agent, audio to flip4-audio; on top it's the same PacketFrame
/// protocol the S26 speaks over RFCOMM. Runs on the main queue; everything here is light.
final class BridgeLink: NSObject, ObservableObject {
    static let serviceUUID = CBUUID(string: "A10F4001-7C3B-4C9A-9E21-8B4F00000010")
    static let controlUUID = CBUUID(string: "A10F4001-7C3B-4C9A-9E21-8B4F00000011")
    static let audioUUID   = CBUUID(string: "A10F4001-7C3B-4C9A-9E21-8B4F00000012")

    enum State: String {
        case off = "Bluetooth is off"
        case unauthorized = "Bluetooth permission denied"
        case searching = "Searching for the Flip4"
        case connecting = "Connecting"
        case pairing = "Pairing (open the Flip4's pairing window)"
        case connected = "Connected"
    }

    @Published private(set) var state: State = .off
    @Published private(set) var status: [String: String] = [:]

    var onControlFrame: ((Frame) -> Void)?
    var onAudioFrame: ((Frame) -> Void)?
    var onConnected: (() -> Void)?
    var onDisconnected: (() -> Void)?

    private var central: CBCentralManager!
    private var peripheral: CBPeripheral?
    private var control: CBCharacteristic?
    private var audio: CBCharacteristic?
    private var controlParser = FrameParser()
    private var audioParser = FrameParser()
    private var outbox: [(CBCharacteristic, Data)] = []
    private var seq: UInt32 = 1
    private let savedKey = "flip4.peripheral"

    var isConnected: Bool { state == .connected }

    override init() {
        super.init()
        // The restore identifier lets iOS relaunch us in the background for BLE events.
        central = CBCentralManager(delegate: self, queue: .main,
                                   options: [CBCentralManagerOptionRestoreIdentifierKey: "flip4.central"])
    }

    // MARK: sending

    func send(_ type: PacketType, _ json: [String: Any] = [:]) {
        guard let c = control else { return }
        enqueue(c, Frame(type, seq: nextSeq(), json: json).encode(), droppable: false)
    }

    /// One 20 ms ADPCM block on the audio characteristic.
    func sendAudio(_ adpcm: Data) {
        guard let a = audio else { return }
        enqueue(a, Frame(type: PacketType.audioAdpcmFrame.rawValue, seq: nextSeq(), payload: adpcm).encode(),
                droppable: true)
    }

    func sendAudioControl(_ type: PacketType) {
        guard let a = audio else { return }
        enqueue(a, Frame(type, seq: nextSeq(), json: [:]).encode(), droppable: false)
    }

    /// Drop the link, even one that looks up or is stuck connecting, and connect again. Keeps the pairing.
    func reconnect() {
        guard central.state == .poweredOn else { return }
        central.stopScan()
        if let p = peripheral { central.cancelPeripheralConnection(p) }
        peripheral = nil
        linkDown()      // before startSearch changes state, so onDisconnected still fires
        startSearch()   // if the old link's disconnect arrives late, didDisconnect connects again
        // Scan as well: a connect to the saved id waits forever if iOS now knows the Flip4 by another one.
        central.scanForPeripherals(withServices: [Self.serviceUUID])
    }

    /// Forget the paired Flip4 and search again.
    func forget() {
        UserDefaults.standard.removeObject(forKey: savedKey)
        reconnect()
    }

    private func nextSeq() -> UInt32 { defer { seq &+= 1 }; return seq }

    private func enqueue(_ c: CBCharacteristic, _ data: Data, droppable: Bool) {
        // ponytail: audio is dropped past ~0.5 s of backlog, so a slow link loses voice, not control.
        if droppable && outbox.count > 25 { return }
        guard let p = peripheral else { return }
        let size = max(20, p.maximumWriteValueLength(for: .withoutResponse))
        var off = 0
        while off < data.count {
            let end = min(off + size, data.count)
            outbox.append((c, data.subdata(in: off..<end)))
            off = end
        }
        drain()
    }

    private func drain() {
        guard let p = peripheral else { outbox.removeAll(); return }
        while !outbox.isEmpty && p.canSendWriteWithoutResponse {
            let (c, chunk) = outbox.removeFirst()
            p.writeValue(chunk, for: c, type: .withoutResponse)
        }
    }

    // MARK: connection

    private func startSearch() {
        guard central.state == .poweredOn else { return }
        if let p = peripheral, p.state != .disconnected {
            // iOS relaunched the app and handed back a live link (willRestoreState): didConnect won't
            // fire for it, so pick it up here. Returning left the app "off" on a working link.
            state = .connecting
            if p.state == .connected { p.discoverServices([Self.serviceUUID]) }
            return
        }
        if let s = UserDefaults.standard.string(forKey: savedKey), let id = UUID(uuidString: s),
           let p = central.retrievePeripherals(withIdentifiers: [id]).first {
            connect(p)   // pending connect: iOS keeps trying, even in the background
            return
        }
        if let p = central.retrieveConnectedPeripherals(withServices: [Self.serviceUUID]).first {
            connect(p)
            return
        }
        state = .searching
        central.scanForPeripherals(withServices: [Self.serviceUUID])
    }

    private func connect(_ p: CBPeripheral) {
        peripheral = p
        p.delegate = self
        state = .connecting
        central.connect(p)
    }

    private func linkDown() {
        let wasUp = state == .connected
        control = nil; audio = nil
        outbox.removeAll()
        controlParser = FrameParser(); audioParser = FrameParser()
        if wasUp { onDisconnected?() }
    }

    private func subscribeAll() {
        guard let p = peripheral else { return }
        for c in [control, audio].compactMap({ $0 }) where !c.isNotifying {
            p.setNotifyValue(true, for: c)
        }
    }

    private func checkReady() {
        guard let c = control, let a = audio, c.isNotifying, a.isNotifying, state != .connected else { return }
        state = .connected
        onConnected?()
    }
}

extension BridgeLink: CBCentralManagerDelegate {
    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        switch central.state {
        case .poweredOn: startSearch()
        case .unauthorized: state = .unauthorized
        default: linkDown(); state = .off
        }
    }

    func centralManager(_ central: CBCentralManager, willRestoreState dict: [String: Any]) {
        if let p = (dict[CBCentralManagerRestoredStatePeripheralsKey] as? [CBPeripheral])?.first {
            peripheral = p
            p.delegate = self
        }
    }

    func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral,
                        advertisementData: [String: Any], rssi RSSI: NSNumber) {
        central.stopScan()
        if let old = self.peripheral {
            if old.state == .connected { return }
            if old != peripheral { central.cancelPeripheralConnection(old) }
        }
        UserDefaults.standard.set(peripheral.identifier.uuidString, forKey: savedKey)
        connect(peripheral)
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        central.stopScan()
        peripheral.discoverServices([Self.serviceUUID])
    }

    func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        guard self.peripheral == peripheral else { return }
        linkDown()
        state = .connecting
        central.connect(peripheral)
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral,
                        error: Error?) {
        guard self.peripheral == peripheral else { return }   // a link we already replaced
        linkDown()
        state = .connecting
        central.connect(peripheral)   // reconnect for as long as the app lives
    }
}

extension BridgeLink: CBPeripheralDelegate {
    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        guard let s = peripheral.services?.first(where: { $0.uuid == Self.serviceUUID }) else {
            central.cancelPeripheralConnection(peripheral)
            return
        }
        peripheral.discoverCharacteristics([Self.controlUUID, Self.audioUUID], for: s)
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        for c in service.characteristics ?? [] {
            if c.uuid == Self.controlUUID { control = c }
            if c.uuid == Self.audioUUID { audio = c }
        }
        // The CCCDs need an encrypted link: the first subscribe makes iOS pair.
        subscribeAll()
        checkReady()   // a restored link can still be subscribed, and then no callback comes
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic,
                    error: Error?) {
        if error != nil {
            // Insufficient authentication: pairing is pending or was refused (window closed). Retry.
            state = .pairing
            DispatchQueue.main.asyncAfter(deadline: .now() + 3) { [weak self] in self?.subscribeAll() }
            return
        }
        checkReady()
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        guard let v = characteristic.value else { return }
        if characteristic.uuid == Self.controlUUID {
            for f in controlParser.feed(v) {
                if f.packetType == .helloAck || f.packetType == .statusResp {
                    status = f.json.mapValues { "\($0)" }
                }
                onControlFrame?(f)
            }
        } else if characteristic.uuid == Self.audioUUID {
            for f in audioParser.feed(v) { onAudioFrame?(f) }
        }
    }

    func peripheralIsReady(toSendWriteWithoutResponse peripheral: CBPeripheral) {
        drain()
    }
}
