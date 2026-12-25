package com.flip4bridge.shared.protocol;

/**
 * Pure-Java IPv4 / TCP / UDP packet inspection and checksum builders used by
 * the S26+ VpnService tunnel and Flip 4 root NAT forwarder.
 */
public final class Ipv4Packet {
    public static final int PROTO_ICMP = 1;
    public static final int PROTO_TCP  = 6;
    public static final int PROTO_UDP  = 17;

    public static final int TCP_FIN = 0x01;
    public static final int TCP_SYN = 0x02;
    public static final int TCP_RST = 0x04;
    public static final int TCP_PSH = 0x08;
    public static final int TCP_ACK = 0x10;

    private Ipv4Packet() {}

    public static boolean isIpv4(byte[] pkt, int len) {
        return len >= 20 && ((pkt[0] >> 4) & 0x0F) == 4;
    }

    public static int ihlBytes(byte[] pkt) {
        return (pkt[0] & 0x0F) * 4;
    }

    public static int protocol(byte[] pkt) {
        return pkt[9] & 0xFF;
    }

    public static int srcIp(byte[] pkt) {
        return readInt(pkt, 12);
    }

    public static int dstIp(byte[] pkt) {
        return readInt(pkt, 16);
    }

    public static int srcPort(byte[] pkt, int l4Off) {
        return ((pkt[l4Off] & 0xFF) << 8) | (pkt[l4Off + 1] & 0xFF);
    }

    public static int dstPort(byte[] pkt, int l4Off) {
        return ((pkt[l4Off + 2] & 0xFF) << 8) | (pkt[l4Off + 3] & 0xFF);
    }

    public static String ipToString(int ip) {
        return ((ip >>> 24) & 0xFF) + "." +
               ((ip >>> 16) & 0xFF) + "." +
               ((ip >>> 8) & 0xFF) + "." +
               (ip & 0xFF);
    }

    public static byte[] buildUdpPacket(
            int srcIp, int srcPort,
            int dstIp, int dstPort,
            byte[] payload, int payloadOff, int payloadLen
    ) {
        int ipLen = 20;
        int udpLen = 8 + payloadLen;
        int totalLen = ipLen + udpLen;
        byte[] pkt = new byte[totalLen];

        writeIpv4Header(pkt, totalLen, PROTO_UDP, srcIp, dstIp);
        writeShort(pkt, 20, srcPort);
        writeShort(pkt, 22, dstPort);
        writeShort(pkt, 24, udpLen);
        writeShort(pkt, 26, 0);
        if (payloadLen > 0) {
            System.arraycopy(payload, payloadOff, pkt, 28, payloadLen);
        }
        int udpCsum = transportChecksum(srcIp, dstIp, PROTO_UDP, pkt, 20, udpLen);
        writeShort(pkt, 26, udpCsum == 0 ? 0xFFFF : udpCsum);
        return pkt;
    }

    public static byte[] buildTcpPacket(
            int srcIp, int srcPort,
            int dstIp, int dstPort,
            long seqNum, long ackNum,
            int flags, int window,
            byte[] payload, int payloadOff, int payloadLen
    ) {
        int ipLen = 20;
        int tcpLen = 20 + payloadLen;
        int totalLen = ipLen + tcpLen;
        byte[] pkt = new byte[totalLen];

        writeIpv4Header(pkt, totalLen, PROTO_TCP, srcIp, dstIp);
        writeShort(pkt, 20, srcPort);
        writeShort(pkt, 22, dstPort);
        writeInt(pkt, 24, (int) seqNum);
        writeInt(pkt, 28, (int) ackNum);
        pkt[32] = (byte) (5 << 4); // 20-byte TCP header
        pkt[33] = (byte) (flags & 0x3F);
        writeShort(pkt, 34, window);
        writeShort(pkt, 36, 0); // checksum placeholder
        writeShort(pkt, 38, 0); // urgent ptr
        if (payloadLen > 0) {
            System.arraycopy(payload, payloadOff, pkt, 40, payloadLen);
        }
        int tcpCsum = transportChecksum(srcIp, dstIp, PROTO_TCP, pkt, 20, tcpLen);
        writeShort(pkt, 36, tcpCsum);
        return pkt;
    }

    private static void writeIpv4Header(byte[] pkt, int totalLen, int proto, int srcIp, int dstIp) {
        pkt[0] = 0x45;
        pkt[1] = 0x00;
        writeShort(pkt, 2, totalLen);
        writeShort(pkt, 4, (int) (System.nanoTime() & 0xFFFF));
        writeShort(pkt, 6, 0x4000); // DF
        pkt[8] = 64; // TTL
        pkt[9] = (byte) proto;
        writeShort(pkt, 10, 0);
        writeInt(pkt, 12, srcIp);
        writeInt(pkt, 16, dstIp);
        int ipCsum = onesComplementSum(pkt, 0, 20, 0);
        writeShort(pkt, 10, (~ipCsum) & 0xFFFF);
    }

    public static int transportChecksum(int srcIp, int dstIp, int proto, byte[] l4, int l4Off, int l4Len) {
        long sum = 0;
        sum += (srcIp >>> 16) & 0xFFFF;
        sum += srcIp & 0xFFFF;
        sum += (dstIp >>> 16) & 0xFFFF;
        sum += dstIp & 0xFFFF;
        sum += proto & 0xFF;
        sum += l4Len & 0xFFFF;
        int folded = onesComplementSum(l4, l4Off, l4Len, sum);
        return (~folded) & 0xFFFF;
    }

    private static int onesComplementSum(byte[] buf, int off, int len, long initialSum) {
        long sum = initialSum;
        int i = off;
        int end = off + len;
        while (i + 1 < end) {
            sum += ((buf[i] & 0xFF) << 8) | (buf[i + 1] & 0xFF);
            i += 2;
        }
        if (i < end) {
            sum += (buf[i] & 0xFF) << 8;
        }
        while ((sum >>> 16) != 0) {
            sum = (sum & 0xFFFF) + (sum >>> 16);
        }
        return (int) sum;
    }

    public static int readInt(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24)
                | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8)
                | (b[off + 3] & 0xFF);
    }

    public static long readUInt(byte[] b, int off) {
        return readInt(b, off) & 0xFFFFFFFFL;
    }

    public static void writeInt(byte[] b, int off, int v) {
        b[off] = (byte) ((v >>> 24) & 0xFF);
        b[off + 1] = (byte) ((v >>> 16) & 0xFF);
        b[off + 2] = (byte) ((v >>> 8) & 0xFF);
        b[off + 3] = (byte) (v & 0xFF);
    }

    public static void writeShort(byte[] b, int off, int v) {
        b[off] = (byte) ((v >>> 8) & 0xFF);
        b[off + 1] = (byte) (v & 0xFF);
    }
}
