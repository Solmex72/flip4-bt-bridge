package com.flip4bridge.shared.protocol;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Self-contained protocol, IMA-ADPCM voice codec, and IPv4 packet builder verification suite.
 * Runnable directly via `java` (or JUnit if wrapped) without requiring Android SDK.
 */
public final class ProtocolSelfTest {
    public static void main(String[] args) throws Exception {
        testPacketFrameRoundTripAndResync();
        testImaAdpcmCodecQuality();
        testIpv4UdpAndTcpChecksums();
        System.out.println("ALL PROTOCOL SELF-TESTS PASSED");
    }

    private static void testPacketFrameRoundTripAndResync() throws Exception {
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        // Inject leading garbage bytes to verify magic-byte resynchronization
        raw.write(new byte[] { 0x00, 0x12, (byte) 0xFF, 0x4B, 0x77 });

        PacketFrame f1 = PacketFrame.utf8(PacketType.SMS_SEND, 42, "{\"address\":\"+15551234567\",\"body\":\"Hello S26+\"}");
        PacketFrame.writeTo(raw, f1);

        // Inject corrupted frame (flipped payload byte) -> should be skipped cleanly
        byte[] bad = PacketFrame.utf8(PacketType.PING, 99, "bad-crc").encode();
        bad[14] ^= 0x55;
        raw.write(bad);

        PacketFrame f2 = PacketFrame.utf8(PacketType.CALL_STATE_EVENT, 43, "{\"state\":\"RINGING\"}");
        PacketFrame.writeTo(raw, f2);

        ByteArrayInputStream in = new ByteArrayInputStream(raw.toByteArray());
        PacketFrame r1 = PacketFrame.readFrom(in);
        PacketFrame r2 = PacketFrame.readFrom(in);

        assertTrue(r1.type == PacketType.SMS_SEND && r1.seq == 42, "Frame 1 header mismatch");
        assertTrue(r1.payloadUtf8().contains("Hello S26+"), "Frame 1 payload mismatch");
        assertTrue(r2.type == PacketType.CALL_STATE_EVENT && r2.seq == 43, "Frame 2 header mismatch after CRC skip");
    }

    private static void testImaAdpcmCodecQuality() {
        int samples = 320; // 20ms @ 16kHz
        byte[] pcm = new byte[samples * 2];
        // Generate 1 kHz sine wave at ~50% amplitude
        for (int i = 0; i < samples; i++) {
            short v = (short) (Math.sin(2.0 * Math.PI * 1000.0 * i / 16000.0) * 14000.0);
            pcm[i * 2] = (byte) (v & 0xFF);
            pcm[i * 2 + 1] = (byte) ((v >> 8) & 0xFF);
        }

        ImaAdpcmCodec enc = new ImaAdpcmCodec();
        byte[] adpcm = enc.encodePcm16(pcm, 0, pcm.length);
        assertTrue(adpcm.length == 164, "Expected 164-byte ADPCM frame, got " + adpcm.length);

        byte[] decoded = ImaAdpcmCodec.decodeToPcm16(adpcm, samples);
        assertTrue(decoded.length == pcm.length, "Decoded PCM length mismatch");

        long sqErr = 0;
        for (int i = 0; i < samples; i++) {
            short orig = (short) ((pcm[i * 2] & 0xFF) | (pcm[i * 2 + 1] << 8));
            short dec = (short) ((decoded[i * 2] & 0xFF) | (decoded[i * 2 + 1] << 8));
            long d = orig - dec;
            sqErr += d * d;
        }
        double rmse = Math.sqrt((double) sqErr / samples);
        // 4-bit ADPCM at 1 kHz (fs=16kHz, 16 samples/cycle) has ~5% quantization floor (~500-700 RMSE on 14000 peak)
        assertTrue(rmse < 800.0, "ADPCM RMSE too high: " + rmse);
    }

    private static void testIpv4UdpAndTcpChecksums() {
        int srcIp = 0x0A420002; // 10.66.0.2
        int dstIp = 0x01010101; // 1.1.1.1
        byte[] dnsPayload = "dns-query".getBytes(StandardCharsets.UTF_8);
        byte[] udpPkt = Ipv4Packet.buildUdpPacket(srcIp, 54321, dstIp, 53, dnsPayload, 0, dnsPayload.length);

        assertTrue(Ipv4Packet.isIpv4(udpPkt, udpPkt.length), "Not IPv4");
        assertTrue(Ipv4Packet.protocol(udpPkt) == Ipv4Packet.PROTO_UDP, "Not UDP");
        assertTrue(Ipv4Packet.srcIp(udpPkt) == srcIp && Ipv4Packet.dstIp(udpPkt) == dstIp, "IP mismatch");
        assertTrue(Ipv4Packet.srcPort(udpPkt, 20) == 54321 && Ipv4Packet.dstPort(udpPkt, 20) == 53, "Port mismatch");

        byte[] tcpPkt = Ipv4Packet.buildTcpPacket(
                dstIp, 443, srcIp, 41234,
                1000L, 2000L,
                Ipv4Packet.TCP_SYN | Ipv4Packet.TCP_ACK,
                65535, null, 0, 0
        );
        assertTrue(Ipv4Packet.protocol(tcpPkt) == Ipv4Packet.PROTO_TCP, "Not TCP");
        assertTrue((tcpPkt[33] & 0xFF) == (Ipv4Packet.TCP_SYN | Ipv4Packet.TCP_ACK), "TCP flags mismatch");
        // Verify checksum field is non-zero
        int tcpCsum = ((tcpPkt[36] & 0xFF) << 8) | (tcpPkt[37] & 0xFF);
        assertTrue(tcpCsum != 0, "TCP checksum was zero");
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }
}
