import Foundation

// The wire protocol, byte-compatible with shared/.../PacketFrame.java, ImaAdpcmCodec.java
// and native/pframe.h + adpcm.h. Foundation only, so CI can self-check it with swiftc.

/// Packet types we use (see PacketType.java). Others (PAN, Wi-Fi, TUN) are parsed and ignored.
enum PacketType: UInt8 {
    case hello = 0x01, helloAck = 0x02, ping = 0x03, pong = 0x04
    case statusReq = 0x10, statusResp = 0x11
    case smsSyncReq = 0x20, smsSyncResp = 0x21, smsSend = 0x22, smsSendResult = 0x23
    case smsIncoming = 0x24, smsMarkRead = 0x25
    case callLogSyncReq = 0x32, callLogSyncResp = 0x33
    case callDial = 0x40, callAnswer = 0x41, callHangup = 0x42, callDtmf = 0x43
    case callMute = 0x44, callStateEvent = 0x45
    case audioConfig = 0x50, audioAdpcmFrame = 0x51, audioStop = 0x53
}

/// [F4 4B][ver=1][type][seq:u32 BE][len:u32 BE][payload][crc32:u32 BE over header+payload]
struct Frame {
    let type: UInt8
    let seq: UInt32
    let payload: Data

    static let maxPayload = 1 << 20

    init(type: UInt8, seq: UInt32, payload: Data) {
        self.type = type; self.seq = seq; self.payload = payload
    }

    init(_ type: PacketType, seq: UInt32, json: [String: Any]) {
        let data = (try? JSONSerialization.data(withJSONObject: json)) ?? Data("{}".utf8)
        self.init(type: type.rawValue, seq: seq, payload: data)
    }

    var packetType: PacketType? { PacketType(rawValue: type) }

    var json: [String: Any] {
        (try? JSONSerialization.jsonObject(with: payload)) as? [String: Any] ?? [:]
    }

    func encode() -> Data {
        var d = [UInt8]()
        d.reserveCapacity(16 + payload.count)
        d += [0xF4, 0x4B, 0x01, type]
        d += be32(seq)
        d += be32(UInt32(payload.count))
        d += payload
        d += be32(crc32(d))
        return Data(d)
    }
}

private func be32(_ v: UInt32) -> [UInt8] {
    [UInt8(truncatingIfNeeded: v >> 24), UInt8(truncatingIfNeeded: v >> 16),
     UInt8(truncatingIfNeeded: v >> 8), UInt8(truncatingIfNeeded: v)]
}

private let crcTable: [UInt32] = (0..<256).map { i -> UInt32 in
    var c = UInt32(i)
    for _ in 0..<8 { c = (c & 1) != 0 ? 0xEDB88320 ^ (c >> 1) : c >> 1 }
    return c
}

/// zlib / java.util.zip.CRC32.
func crc32<S: Sequence>(_ bytes: S) -> UInt32 where S.Element == UInt8 {
    var c: UInt32 = 0xFFFFFFFF
    for b in bytes { c = crcTable[Int((c ^ UInt32(b)) & 0xFF)] ^ (c >> 8) }
    return c ^ 0xFFFFFFFF
}

/// Reassembles frames from a byte stream. BLE notifications arrive in MTU-sized pieces,
/// so a frame may span several. Resyncs on the magic and drops bad CRCs, like readFrom.
struct FrameParser {
    private var buf = [UInt8]()

    mutating func feed(_ data: Data) -> [Frame] {
        buf += data
        var out = [Frame]()
        var i = 0
        while true {
            while i + 1 < buf.count && !(buf[i] == 0xF4 && buf[i + 1] == 0x4B) { i += 1 }
            if buf.count - i < 12 { break }
            let len = Int(be32At(i + 8))
            if buf[i + 2] != 0x01 || len > Frame.maxPayload { i += 2; continue }
            let total = 12 + len + 4
            if buf.count - i < total { break }
            if crc32(buf[i..<(i + 12 + len)]) == be32At(i + 12 + len) {
                out.append(Frame(type: buf[i + 3], seq: be32At(i + 4),
                                 payload: Data(buf[(i + 12)..<(i + 12 + len)])))
                i += total
            } else {
                i += 2
            }
        }
        buf.removeFirst(i)
        return out
    }

    private func be32At(_ o: Int) -> UInt32 {
        UInt32(buf[o]) << 24 | UInt32(buf[o + 1]) << 16 | UInt32(buf[o + 2]) << 8 | UInt32(buf[o + 3])
    }
}

/// IMA-ADPCM block: [first sample i16 LE][step index][0][nibbles, low nibble first].
/// 20 ms at 16 kHz = 320 samples -> 164 bytes.
struct ImaAdpcm {
    static let frameSamples = 320

    private static let steps: [Int32] = [
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
        50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
        337, 371, 408, 449, 494, 544, 598, 658, 724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552,
        1707, 1878, 2066, 2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484,
        7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899, 15289, 16818, 18500, 20350, 22385,
        24623, 27086, 29794, 32767]
    private static let indexTable = [-1, -1, -1, -1, 2, 4, 6, 8, -1, -1, -1, -1, 2, 4, 6, 8]

    private var encStepIndex = 0

    mutating func encode(_ pcm: [Int16]) -> Data {
        guard let first = pcm.first else { return Data() }
        var predictor = Int32(first)
        var stepIndex = encStepIndex
        if stepIndex == 0 && pcm.count > 1 {
            let initialDelta = abs(Int32(pcm[1]) - Int32(first)) / 2
            while stepIndex < Self.steps.count - 1 && Self.steps[stepIndex] < initialDelta { stepIndex += 1 }
        }
        var out = [UInt8](repeating: 0, count: 4 + pcm.count / 2)
        out[0] = UInt8(truncatingIfNeeded: first)
        out[1] = UInt8(truncatingIfNeeded: first >> 8)
        out[2] = UInt8(stepIndex & 0x7F)
        var o = 4, high = false
        var packed: UInt8 = 0
        for i in 1..<pcm.count {
            let step = Self.steps[stepIndex]
            var diff = Int32(pcm[i]) - predictor
            var nibble = 0
            if diff < 0 { nibble = 8; diff = -diff }
            var mask = 4, temp = step
            for _ in 0..<3 {
                if diff >= temp { nibble |= mask; diff -= temp }
                temp >>= 1; mask >>= 1
            }
            predictor = Self.apply(predictor, step, nibble)
            stepIndex = Self.clampStep(stepIndex + Self.indexTable[nibble])
            if !high { packed = UInt8(nibble); high = true }
            else { packed |= UInt8(nibble) << 4; out[o] = packed; o += 1; high = false }
        }
        if high { out[o] = packed }
        encStepIndex = stepIndex
        return Data(out)
    }

    static func decode(_ data: Data, expectedSamples: Int = frameSamples) -> [Int16] {
        let a = [UInt8](data)
        guard a.count >= 4 else { return [] }
        var predictor = Int32(Int16(bitPattern: UInt16(a[0]) | UInt16(a[1]) << 8))
        var stepIndex = clampStep(Int(a[2] & 0x7F))
        let maxSamples = 1 + (a.count - 4) * 2
        let n = expectedSamples > 0 ? min(expectedSamples, maxSamples) : maxSamples
        var pcm = [Int16](repeating: 0, count: n)
        pcm[0] = Int16(predictor)
        var inIdx = 4, high = false
        var cur: UInt8 = 0
        for i in 1..<n {
            let nibble: Int
            if !high { cur = a[inIdx]; inIdx += 1; nibble = Int(cur & 0x0F); high = true }
            else { nibble = Int(cur >> 4); high = false }
            predictor = apply(predictor, steps[stepIndex], nibble)
            stepIndex = clampStep(stepIndex + indexTable[nibble])
            pcm[i] = Int16(predictor)
        }
        return pcm
    }

    private static func apply(_ p: Int32, _ step: Int32, _ nibble: Int) -> Int32 {
        var diffQ = step >> 3
        if nibble & 4 != 0 { diffQ += step }
        if nibble & 2 != 0 { diffQ += step >> 1 }
        if nibble & 1 != 0 { diffQ += step >> 2 }
        let v = nibble & 8 != 0 ? p - diffQ : p + diffQ
        return min(32767, max(-32768, v))
    }

    private static func clampStep(_ i: Int) -> Int { min(88, max(0, i)) }
}
