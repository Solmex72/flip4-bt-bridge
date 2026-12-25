package com.flip4bridge.shared.protocol;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;

/**
 * Binary RFCOMM framing:
 *   [2B Magic: 0xF4, 0x4B]
 *   [1B Version: 0x01]
 *   [1B PacketType]
 *   [4B Sequence]
 *   [4B PayloadLength]
 *   [N B Payload]
 *   [4B CRC32 over header[0..11] + payload]
 */
public final class PacketFrame {
    public static final byte MAGIC_0 = (byte) 0xF4;
    public static final byte MAGIC_1 = (byte) 0x4B;
    public static final int VERSION = 1;
    public static final int HEADER_SIZE = 12;
    public static final int TRAILER_SIZE = 4;
    public static final int MAX_PAYLOAD_BYTES = 1024 * 1024; // 1 MiB safety limit

    public final PacketType type;
    public final int seq;
    public final byte[] payload;

    public PacketFrame(PacketType type, int seq, byte[] payload) {
        this.type = type;
        this.seq = seq;
        this.payload = payload != null ? payload : new byte[0];
    }

    public static PacketFrame utf8(PacketType type, int seq, String text) {
        byte[] data = text != null ? text.getBytes(StandardCharsets.UTF_8) : new byte[0];
        return new PacketFrame(type, seq, data);
    }

    public String payloadUtf8() {
        return new String(payload, StandardCharsets.UTF_8);
    }

    public byte[] encode() {
        if (payload.length > MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException("Payload too large: " + payload.length);
        }
        ByteBuffer buf = ByteBuffer.allocate(HEADER_SIZE + payload.length + TRAILER_SIZE)
                .order(ByteOrder.BIG_ENDIAN);
        buf.put(MAGIC_0);
        buf.put(MAGIC_1);
        buf.put((byte) VERSION);
        buf.put((byte) type.code);
        buf.putInt(seq);
        buf.putInt(payload.length);
        buf.put(payload);

        CRC32 crc = new CRC32();
        crc.update(buf.array(), 0, HEADER_SIZE + payload.length);
        buf.putInt((int) crc.getValue());
        return buf.array();
    }

    public static void writeTo(OutputStream out, PacketFrame frame) throws IOException {
        byte[] encoded = frame.encode();
        synchronized (out) {
            out.write(encoded);
            out.flush();
        }
    }

    /**
     * Reads one verified frame from the stream, resynchronizing on magic bytes if needed.
     */
    public static PacketFrame readFrom(InputStream in) throws IOException {
        while (true) {
            int b0 = in.read();
            if (b0 < 0) throw new EOFException("Stream closed");
            if ((byte) b0 != MAGIC_0) continue;

            int b1 = in.read();
            if (b1 < 0) throw new EOFException("Stream closed");
            if ((byte) b1 != MAGIC_1) continue;

            byte[] headerRest = readExact(in, HEADER_SIZE - 2);
            int version = headerRest[0] & 0xFF;
            int typeCode = headerRest[1] & 0xFF;
            PacketType type = PacketType.fromCode(typeCode);

            ByteBuffer hb = ByteBuffer.wrap(headerRest, 2, 8).order(ByteOrder.BIG_ENDIAN);
            int seq = hb.getInt();
            int len = hb.getInt();

            if (version != VERSION || type == null || len < 0 || len > MAX_PAYLOAD_BYTES) {
                continue; // Resync on next magic header
            }

            byte[] payload = readExact(in, len);
            byte[] crcBytes = readExact(in, TRAILER_SIZE);
            int expectedCrc = ByteBuffer.wrap(crcBytes).order(ByteOrder.BIG_ENDIAN).getInt();

            CRC32 crc = new CRC32();
            crc.update(MAGIC_0);
            crc.update(MAGIC_1);
            crc.update(headerRest);
            crc.update(payload);
            int actualCrc = (int) crc.getValue();

            if (actualCrc != expectedCrc) {
                continue; // Corrupted frame, resync
            }
            return new PacketFrame(type, seq, payload);
        }
    }

    private static byte[] readExact(InputStream in, int length) throws IOException {
        byte[] buf = new byte[length];
        int off = 0;
        while (off < length) {
            int n = in.read(buf, off, length - off);
            if (n < 0) {
                throw new EOFException("Unexpected EOF after " + off + "/" + length + " bytes");
            }
            off += n;
        }
        return buf;
    }
}
