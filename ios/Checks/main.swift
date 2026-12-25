// Protocol self-check, run in CI on the Mac host before the app build:
//   swiftc ios/Flip4Link/Protocol.swift ios/Checks/main.swift -o check && ./check
import Foundation

func check(_ ok: Bool, _ what: String) {
    if !ok { print("FAIL: \(what)"); exit(1) }
}

// CRC32 standard check value.
check(crc32(Array("123456789".utf8)) == 0xCBF43926, "crc32 check value")

// A frame built by Python zlib (same CRC as Java): SMS_INCOMING, seq 7, {"a":1}.
let reference: [UInt8] = [0xf4, 0x4b, 0x01, 0x24, 0x00, 0x00, 0x00, 0x07, 0x00, 0x00, 0x00, 0x07,
                          0x7b, 0x22, 0x61, 0x22, 0x3a, 0x31, 0x7d, 0x67, 0x67, 0xd1, 0x1b]
check(Frame(type: 0x24, seq: 7, payload: Data("{\"a\":1}".utf8)).encode() == Data(reference), "encode matches Java/zlib")

// Parser: junk, the reference split into 5-byte BLE-sized pieces, a corrupt frame, a good one.
var parser = FrameParser()
var corrupt = reference; corrupt[13] ^= 0xFF
let second = Frame(.smsSend, seq: 9, json: ["address": "555", "body": "hi"]).encode()
let stream = Data([0x00, 0xF4, 0x11]) + Data(reference) + Data(corrupt) + second
var got = [Frame]()
var off = 0
while off < stream.count {
    let end = min(off + 5, stream.count)
    got += parser.feed(stream.subdata(in: off..<end))
    off = end
}
check(got.count == 2, "parser yields 2 frames, got \(got.count)")
check(got[0].type == 0x24 && got[0].seq == 7 && got[0].json["a"] as? Int == 1, "first frame intact")
check(got[1].packetType == .smsSend && got[1].json["body"] as? String == "hi", "recovered after corrupt frame")

// ADPCM: a 20 ms 440 Hz tone survives encode/decode (lossy, so compare by SNR) at the right size.
var enc = ImaAdpcm()
let tone = (0..<ImaAdpcm.frameSamples).map { Int16(8000 * sin(2 * Double.pi * 440 * Double($0) / 16000)) }
let block = enc.encode(tone)
check(block.count == 164, "320 samples -> 164 bytes, got \(block.count)")
let back = ImaAdpcm.decode(block)
check(back.count == 320, "decode length")
var sig = 0.0, noise = 0.0
for i in 0..<320 { sig += Double(tone[i]) * Double(tone[i]); let e = Double(tone[i]) - Double(back[i]); noise += e * e }
let snr = 10 * log10(sig / max(noise, 1))
check(snr > 15, "ADPCM SNR \(snr) dB")

print("protocol self-check ok (ADPCM SNR \(Int(snr)) dB)")
