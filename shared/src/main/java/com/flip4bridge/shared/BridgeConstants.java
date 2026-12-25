package com.flip4bridge.shared;

import java.util.UUID;

/**
 * Shared constants across the Flip 4 host, root daemon, and Samsung S26+ client APKs.
 */
public final class BridgeConstants {
    private BridgeConstants() {}

    // Three independent Bluetooth Classic RFCOMM service channels so voice audio,
    // control/SMS signaling, and IPv4 tunnel traffic never head-of-line block each other.
    public static final UUID UUID_CONTROL = UUID.fromString("a10f4001-7c3b-4c9a-9e21-8b4f00000001");
    public static final UUID UUID_AUDIO   = UUID.fromString("a10f4001-7c3b-4c9a-9e21-8b4f00000002");
    public static final UUID UUID_DATA    = UUID.fromString("a10f4001-7c3b-4c9a-9e21-8b4f00000003");

    public static final String SDP_NAME_CONTROL = "Flip4BridgeControl";
    public static final String SDP_NAME_AUDIO   = "Flip4BridgeAudio";
    public static final String SDP_NAME_DATA    = "Flip4BridgeData";

    // Local abstract Unix socket exposed by :flip4-root-daemon on the Flip 4
    public static final String ROOT_SOCKET_NAME = "flip4_root_bridge";

    // Package names & IPC binding constants on Samsung S26+
    public static final String PKG_S26_LINK     = "com.flip4bridge.s26.link";
    public static final String PKG_S26_PHONE    = "com.flip4bridge.s26.phone";
    public static final String PKG_S26_MESSAGES = "com.flip4bridge.s26.messages";
    public static final String PKG_FLIP4_HOST   = "com.flip4bridge.flip4.host";

    public static final String ACTION_BIND_BRIDGE = "com.flip4bridge.action.BIND_BRIDGE";
    public static final String CLASS_BRIDGE_SERVICE = "com.flip4bridge.s26.link.BtLinkService";

    // Broadcasts emitted by s26-link for Phone / Messages wakeups when not currently bound
    public static final String ACTION_INCOMING_CALL = "com.flip4bridge.event.INCOMING_CALL";
    public static final String ACTION_INCOMING_SMS  = "com.flip4bridge.event.INCOMING_SMS";
    public static final String ACTION_LINK_STATE    = "com.flip4bridge.event.LINK_STATE";

    // Voice audio parameters (16 kHz mono 16-bit PCM encoded with 4:1 IMA-ADPCM)
    public static final int AUDIO_SAMPLE_RATE = 16000;
    public static final int AUDIO_FRAME_SAMPLES = 320; // 20 ms per frame
    public static final int AUDIO_PCM_FRAME_BYTES = AUDIO_FRAME_SAMPLES * 2; // 640 bytes

    // VPN Tunnel parameters
    public static final String VPN_LOCAL_IPV4  = "10.66.0.2";
    public static final String VPN_GATEWAY_IPV4 = "10.66.0.1";
    public static final String VPN_DNS_IPV4    = "1.1.1.1";
    public static final int VPN_MTU            = 1400;

    // Protocol version
    public static final int PROTOCOL_VERSION = 1;
}
