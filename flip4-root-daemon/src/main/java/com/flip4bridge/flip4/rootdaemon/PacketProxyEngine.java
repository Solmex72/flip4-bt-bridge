package com.flip4bridge.flip4.rootdaemon;

import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.util.Log;

import com.flip4bridge.shared.protocol.Ipv4Packet;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Pure-Java userspace IPv4 TCP/UDP NAT forwarder running inside :flip4-root-daemon (uid=0).
 * Reads raw IPv4 packets forwarded from S26+ VpnService over Bluetooth RFCOMM -> @flip4_root_data,
 * forwards UDP/DNS and TCP streams out through the Flip 4's active cellular connection, and sends
 * synthesized IPv4 reply packets back to S26+ VpnService.
 */
public final class PacketProxyEngine {
    private static final String TAG = "PacketProxyEngine";
    private static final int MAX_TCP_SEGMENT = 1340;

    private final String socketName;
    private final ExecutorService workers = Executors.newCachedThreadPool();

    private final Map<FlowKey, UdpSession> udpSessions = new ConcurrentHashMap<>();
    private final Map<FlowKey, TcpSession> tcpSessions = new ConcurrentHashMap<>();

    private volatile DataOutputStream currentOut;
    private Selector tcpSelector;

    public PacketProxyEngine(String socketName) {
        this.socketName = socketName;
    }

    public void serveLoop() {
        try {
            tcpSelector = Selector.open();
            workers.submit(this::tcpIoLoop);
            workers.submit(this::cleanupLoop);
        } catch (IOException e) {
            Log.e(TAG, "Failed opening selector", e);
            return;
        }

        try (LocalServerSocket server = new LocalServerSocket(socketName)) {
            while (true) {
                LocalSocket sock = server.accept();
                handleDataClient(sock);
            }
        } catch (Throwable t) {
            Log.e(TAG, "Data socket server failed", t);
        }
    }

    private void handleDataClient(LocalSocket sock) {
        try (LocalSocket s = sock;
             DataInputStream in = new DataInputStream(s.getInputStream());
             DataOutputStream out = new DataOutputStream(s.getOutputStream())) {
            currentOut = out;
            while (true) {
                int len = in.readInt();
                if (len <= 0 || len > 65535) break;
                byte[] pkt = new byte[len];
                in.readFully(pkt);
                handleOutboundIpPacket(pkt, len);
            }
        } catch (EOFException ignored) {
        } catch (Throwable t) {
            Log.w(TAG, "Data client ended", t);
        } finally {
            currentOut = null;
        }
    }

    private void handleOutboundIpPacket(byte[] pkt, int len) {
        if (!Ipv4Packet.isIpv4(pkt, len)) return;
        int ihl = Ipv4Packet.ihlBytes(pkt);
        if (len < ihl + 8) return;

        int proto = Ipv4Packet.protocol(pkt);
        int srcIp = Ipv4Packet.srcIp(pkt);
        int dstIp = Ipv4Packet.dstIp(pkt);
        int srcPort = Ipv4Packet.srcPort(pkt, ihl);
        int dstPort = Ipv4Packet.dstPort(pkt, ihl);
        FlowKey key = new FlowKey(srcIp, srcPort, dstIp, dstPort);

        if (proto == Ipv4Packet.PROTO_UDP) {
            int udpLen = ((pkt[ihl + 4] & 0xFF) << 8) | (pkt[ihl + 5] & 0xFF);
            int payloadOff = ihl + 8;
            int payloadLen = Math.min(len - payloadOff, udpLen - 8);
            if (payloadLen < 0) return;
            forwardUdp(key, pkt, payloadOff, payloadLen);
        } else if (proto == Ipv4Packet.PROTO_TCP && len >= ihl + 20) {
            int tcpHdrBytes = ((pkt[ihl + 12] >> 4) & 0x0F) * 4;
            if (len < ihl + tcpHdrBytes) return;
            int flags = pkt[ihl + 13] & 0x3F;
            long seq = Ipv4Packet.readUInt(pkt, ihl + 4);
            long ack = Ipv4Packet.readUInt(pkt, ihl + 8);
            int payloadOff = ihl + tcpHdrBytes;
            int payloadLen = len - payloadOff;
            forwardTcp(key, flags, seq, ack, pkt, payloadOff, payloadLen);
        }
    }

    private void forwardUdp(FlowKey key, byte[] pkt, int off, int len) {
        try {
            UdpSession session = udpSessions.get(key);
            if (session == null) {
                DatagramChannel ch = DatagramChannel.open();
                ch.configureBlocking(true);
                InetAddress dstAddr = InetAddress.getByName(Ipv4Packet.ipToString(key.dstIp));
                ch.connect(new InetSocketAddress(dstAddr, key.dstPort));
                session = new UdpSession(key, ch);
                udpSessions.put(key, session);
                final UdpSession s = session;
                workers.submit(() -> runUdpReader(s));
            }
            session.lastActiveMs = System.currentTimeMillis();
            session.channel.write(ByteBuffer.wrap(pkt, off, len));
        } catch (IOException e) {
            udpSessions.remove(key);
        }
    }

    private void runUdpReader(UdpSession session) {
        ByteBuffer buf = ByteBuffer.allocate(4096);
        try {
            while (udpSessions.containsKey(session.key)) {
                buf.clear();
                int n = session.channel.read(buf);
                if (n < 0) break;
                session.lastActiveMs = System.currentTimeMillis();
                byte[] reply = Ipv4Packet.buildUdpPacket(
                        session.key.dstIp, session.key.dstPort,
                        session.key.srcIp, session.key.srcPort,
                        buf.array(), 0, n
                );
                sendToS26(reply);
            }
        } catch (IOException ignored) {
        } finally {
            udpSessions.remove(session.key);
            try { session.channel.close(); } catch (IOException ignored) {}
        }
    }

    private void forwardTcp(FlowKey key, int flags, long seq, long ack,
                            byte[] pkt, int off, int len) {
        TcpSession session = tcpSessions.get(key);
        if ((flags & Ipv4Packet.TCP_RST) != 0) {
            if (session != null) closeTcp(session, false);
            return;
        }
        if ((flags & Ipv4Packet.TCP_SYN) != 0 && session == null) {
            try {
                SocketChannel ch = SocketChannel.open();
                ch.configureBlocking(false);
                InetAddress dst = InetAddress.getByName(Ipv4Packet.ipToString(key.dstIp));
                ch.connect(new InetSocketAddress(dst, key.dstPort));
                TcpSession created = new TcpSession(key, ch, seq + 1);
                tcpSessions.put(key, created);
                synchronized (tcpSelector) {
                    tcpSelector.wakeup();
                    ch.register(tcpSelector, SelectionKey.OP_CONNECT, created);
                }
            } catch (IOException e) {
                emitTcp(key, 0, seq + 1, Ipv4Packet.TCP_RST | Ipv4Packet.TCP_ACK, null, 0, 0);
            }
            return;
        }
        if (session == null) return;
        session.lastActiveMs = System.currentTimeMillis();

        if (len > 0) {
            session.clientAck = (seq + len) & 0xFFFFFFFFL;
            try {
                ByteBuffer bb = ByteBuffer.wrap(pkt, off, len);
                while (bb.hasRemaining()) {
                    session.channel.write(bb);
                }
                emitTcp(key, session.serverSeq, session.clientAck, Ipv4Packet.TCP_ACK, null, 0, 0);
            } catch (IOException e) {
                closeTcp(session, true);
                return;
            }
        }
        if ((flags & Ipv4Packet.TCP_FIN) != 0) {
            session.clientAck = (session.clientAck + 1) & 0xFFFFFFFFL;
            emitTcp(key, session.serverSeq, session.clientAck,
                    Ipv4Packet.TCP_FIN | Ipv4Packet.TCP_ACK, null, 0, 0);
            session.serverSeq = (session.serverSeq + 1) & 0xFFFFFFFFL;
            closeTcp(session, false);
        }
    }

    private void tcpIoLoop() {
        ByteBuffer readBuf = ByteBuffer.allocate(MAX_TCP_SEGMENT);
        while (true) {
            try {
                tcpSelector.select(250);
                Iterator<SelectionKey> it = tcpSelector.selectedKeys().iterator();
                while (it.hasNext()) {
                    SelectionKey sk = it.next();
                    it.remove();
                    TcpSession session = (TcpSession) sk.attachment();
                    if (session == null || !sk.isValid()) continue;

                    if (sk.isConnectable()) {
                        try {
                            if (session.channel.finishConnect()) {
                                emitTcp(session.key, session.serverSeq, session.clientAck,
                                        Ipv4Packet.TCP_SYN | Ipv4Packet.TCP_ACK, null, 0, 0);
                                session.serverSeq = (session.serverSeq + 1) & 0xFFFFFFFFL;
                                sk.interestOps(SelectionKey.OP_READ);
                            }
                        } catch (IOException e) {
                            closeTcp(session, true);
                        }
                    } else if (sk.isReadable()) {
                        readBuf.clear();
                        try {
                            int n = session.channel.read(readBuf);
                            if (n < 0) {
                                emitTcp(session.key, session.serverSeq, session.clientAck,
                                        Ipv4Packet.TCP_FIN | Ipv4Packet.TCP_ACK, null, 0, 0);
                                session.serverSeq = (session.serverSeq + 1) & 0xFFFFFFFFL;
                                closeTcp(session, false);
                            } else if (n > 0) {
                                session.lastActiveMs = System.currentTimeMillis();
                                emitTcp(session.key, session.serverSeq, session.clientAck,
                                        Ipv4Packet.TCP_PSH | Ipv4Packet.TCP_ACK,
                                        readBuf.array(), 0, n);
                                session.serverSeq = (session.serverSeq + n) & 0xFFFFFFFFL;
                            }
                        } catch (IOException e) {
                            closeTcp(session, true);
                        }
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "Selector loop error", t);
            }
        }
    }

    private void closeTcp(TcpSession session, boolean sendRst) {
        tcpSessions.remove(session.key);
        if (sendRst) {
            emitTcp(session.key, session.serverSeq, session.clientAck,
                    Ipv4Packet.TCP_RST | Ipv4Packet.TCP_ACK, null, 0, 0);
        }
        try { session.channel.close(); } catch (IOException ignored) {}
    }

    private void emitTcp(FlowKey key, long seq, long ack, int flags,
                         byte[] data, int off, int len) {
        byte[] reply = Ipv4Packet.buildTcpPacket(
                key.dstIp, key.dstPort,
                key.srcIp, key.srcPort,
                seq, ack, flags, 65535,
                data, off, len
        );
        sendToS26(reply);
    }

    private void sendToS26(byte[] pkt) {
        DataOutputStream out = currentOut;
        if (out == null) return;
        try {
            synchronized (out) {
                out.writeInt(pkt.length);
                out.write(pkt);
                out.flush();
            }
        } catch (IOException ignored) {
        }
    }

    private void cleanupLoop() {
        while (true) {
            try {
                Thread.sleep(15_000);
                long now = System.currentTimeMillis();
                udpSessions.entrySet().removeIf(e -> {
                    if (now - e.getValue().lastActiveMs > 60_000) {
                        try { e.getValue().channel.close(); } catch (IOException ignored) {}
                        return true;
                    }
                    return false;
                });
                tcpSessions.entrySet().removeIf(e -> {
                    if (now - e.getValue().lastActiveMs > 300_000) {
                        try { e.getValue().channel.close(); } catch (IOException ignored) {}
                        return true;
                    }
                    return false;
                });
            } catch (InterruptedException ignored) {
                return;
            }
        }
    }

    private static final class FlowKey {
        final int srcIp, srcPort, dstIp, dstPort;

        FlowKey(int srcIp, int srcPort, int dstIp, int dstPort) {
            this.srcIp = srcIp;
            this.srcPort = srcPort;
            this.dstIp = dstIp;
            this.dstPort = dstPort;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof FlowKey)) return false;
            FlowKey k = (FlowKey) o;
            return srcIp == k.srcIp && srcPort == k.srcPort && dstIp == k.dstIp && dstPort == k.dstPort;
        }

        @Override
        public int hashCode() {
            int r = srcIp;
            r = 31 * r + srcPort;
            r = 31 * r + dstIp;
            r = 31 * r + dstPort;
            return r;
        }
    }

    private static final class UdpSession {
        final FlowKey key;
        final DatagramChannel channel;
        volatile long lastActiveMs = System.currentTimeMillis();

        UdpSession(FlowKey key, DatagramChannel channel) {
            this.key = key;
            this.channel = channel;
        }
    }

    private static final class TcpSession {
        final FlowKey key;
        final SocketChannel channel;
        volatile long serverSeq = (System.nanoTime() & 0x7FFFFFFFL);
        volatile long clientAck;
        volatile long lastActiveMs = System.currentTimeMillis();

        TcpSession(FlowKey key, SocketChannel channel, long initialClientAck) {
            this.key = key;
            this.channel = channel;
            this.clientAck = initialClientAck;
        }
    }
}
