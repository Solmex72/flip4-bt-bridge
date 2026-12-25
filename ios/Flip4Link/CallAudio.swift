import AVFoundation

/// Call audio over the BLE audio characteristic, the same format flip4-audio speaks to the S26:
/// 16 kHz mono, 20 ms (320-sample) IMA-ADPCM frames each way. CallKit activates the session;
/// we only run the engine between didActivate and didDeactivate.
final class CallAudio {
    private let engine = AVAudioEngine()
    private let player = AVAudioPlayerNode()
    private let play16 = AVAudioFormat(standardFormatWithSampleRate: 16000, channels: 1)!
    private let mic16 = AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: 16000, channels: 1, interleaved: true)!
    private var converter: AVAudioConverter?
    private var encoder = ImaAdpcm()
    private var pending: [Int16] = []      // mic samples waiting for a full 20 ms frame (tap thread only)
    private var queued = 0                  // downlink buffers scheduled, main thread only
    private weak var link: BridgeLink?
    private(set) var running = false
    /// Frames heard from the Flip4 this call, shown on the call screen: 0 means the BLE leg is dead.
    private(set) var rxFrames = 0
    private var restarts = 0
    // Ringback while a call this iPhone dialed connects: the Flip4's downlink carries none.
    private let ringer = AVAudioPlayerNode()
    private lazy var ringbackTone = CallAudio.makeRingback(self.play16)
    private var ringback = false            // wanted; survives engine restarts
    private var ringbackSession = 0
    private var loudFrames = 0

    init() {
        engine.attach(player)
        engine.attach(ringer)
        // iOS stops the engine whenever the call's audio hardware is reconfigured (CallKit
        // activation settling, voice processing, speaker toggles). Nothing played after that.
        NotificationCenter.default.addObserver(forName: .AVAudioEngineConfigurationChange, object: engine,
                                               queue: .main) { [weak self] _ in self?.restart() }
    }

    private func restart() {
        guard running, let link, restarts < 5 else { return }   // a reconfigure loop must not spin
        restarts += 1
        print("call audio: engine reconfigured, restarting")
        running = false
        engine.inputNode.removeTap(onBus: 0)
        player.stop()
        ringer.stop()
        engine.stop()
        queued = 0
        start(link)   // replays ringback if it is still wanted
    }

    func start(_ link: BridgeLink) {
        guard !running else { return }
        self.link = link
        let input = engine.inputNode
        try? input.setVoiceProcessingEnabled(true)   // echo cancellation, like a real call
        let inFmt = input.outputFormat(forBus: 0)
        converter = AVAudioConverter(from: inFmt, to: mic16)
        engine.connect(player, to: engine.mainMixerNode, format: play16)
        engine.connect(ringer, to: engine.mainMixerNode, format: play16)
        encoder = ImaAdpcm()
        pending.removeAll()
        rxFrames = 0
        input.installTap(onBus: 0, bufferSize: 960, format: inFmt) { [weak self] buf, _ in
            self?.uplink(buf)
        }
        do {
            try engine.start()
            player.play()
            running = true
            if ringback { playRingback() }
            link.sendAudioControl(.audioConfig)
        } catch {
            print("call audio failed to start: \(error)")
            input.removeTap(onBus: 0)
        }
    }

    func stop() {
        stopRingback()
        guard running else { return }
        running = false
        restarts = 0
        engine.inputNode.removeTap(onBus: 0)
        player.stop()
        engine.stop()
        queued = 0
        link?.sendAudioControl(.audioStop)
    }

    /// Start ringback for an outgoing call. Plays now if the engine runs, else once didActivate starts it.
    func startRingback() {
        guard !ringback else { return }
        ringback = true
        loudFrames = 0
        ringbackSession += 1
        let session = ringbackSession
        DispatchQueue.main.asyncAfter(deadline: .now() + 60) { [weak self] in   // never ring forever
            if let self, self.ringbackSession == session { self.stopRingback() }
        }
        if running { playRingback() }
    }

    func stopRingback() {
        guard ringback else { return }
        ringback = false
        if running { ringer.stop() }
    }

    private func playRingback() {
        ringer.scheduleBuffer(ringbackTone, at: nil, options: .loops)
        ringer.play()
    }

    /// North American ringback: 440 + 480 Hz, 2 s on / 4 s off, peak ~ -16 dBFS. Both tones end
    /// the 2 s burst on a whole cycle, so the loop has no click.
    private static func makeRingback(_ fmt: AVAudioFormat) -> AVAudioPCMBuffer {
        let rate = fmt.sampleRate
        let on = Int(rate * 2), total = Int(rate * 6)
        let buf = AVAudioPCMBuffer(pcmFormat: fmt, frameCapacity: AVAudioFrameCount(total))!
        buf.frameLength = AVAudioFrameCount(total)
        let out = buf.floatChannelData![0]
        let amp = 0.079   // per tone; summed peak 0.158
        for i in 0..<total {
            let w = 2 * Double.pi * Double(i) / rate
            out[i] = i < on ? Float(amp * (sin(440 * w) + sin(480 * w))) : 0
        }
        return buf
    }

    /// Flip4 -> earpiece. Called on the main queue for every AUDIO_ADPCM_FRAME.
    func playDownlink(_ frame: Frame) {
        guard frame.packetType == .audioAdpcmFrame else { return }
        rxFrames += 1
        guard running else { return }
        let pcm = ImaAdpcm.decode(frame.payload)
        if ringback {
            // Far end picked up: a run of loud frames, so comfort noise can't end it (same as Android).
            let peak = pcm.reduce(0) { max($0, abs(Int($1))) }
            loudFrames = peak > 1500 ? loudFrames + 1 : 0
            if loudFrames >= 8 { stopRingback() }
        }
        // ponytail: fixed ~200 ms jitter cap, older audio is dropped. Tune if it's choppy or laggy.
        if queued > 10 { return }
        guard let buf = AVAudioPCMBuffer(pcmFormat: play16, frameCapacity: AVAudioFrameCount(pcm.count)) else { return }
        buf.frameLength = AVAudioFrameCount(pcm.count)
        let out = buf.floatChannelData![0]
        for i in 0..<pcm.count { out[i] = Float(pcm[i]) / 32768 }
        queued += 1
        player.scheduleBuffer(buf) { [weak self] in
            DispatchQueue.main.async { if let s = self, s.queued > 0 { s.queued -= 1 } }
        }
    }

    /// Mic -> Flip4: resample to 16 kHz Int16, cut 20 ms frames, ADPCM, send. Audio thread.
    private func uplink(_ buf: AVAudioPCMBuffer) {
        guard let converter else { return }
        let cap = AVAudioFrameCount(Double(buf.frameLength) * 16000 / buf.format.sampleRate) + 32
        guard let out = AVAudioPCMBuffer(pcmFormat: mic16, frameCapacity: cap) else { return }
        var fed = false
        var err: NSError?
        converter.convert(to: out, error: &err) { _, status in
            if fed { status.pointee = .noDataNow; return nil }
            fed = true
            status.pointee = .haveData
            return buf
        }
        guard err == nil, let s = out.int16ChannelData?[0] else { return }
        pending += UnsafeBufferPointer(start: s, count: Int(out.frameLength))
        while pending.count >= ImaAdpcm.frameSamples {
            let block = encoder.encode(Array(pending.prefix(ImaAdpcm.frameSamples)))
            pending.removeFirst(ImaAdpcm.frameSamples)
            DispatchQueue.main.async { [weak self] in self?.link?.sendAudio(block) }
        }
    }
}
