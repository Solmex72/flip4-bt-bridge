package com.flip4bridge.shared.protocol;

/**
 * Wire packet types across the Bluetooth RFCOMM channels.
 */
public enum PacketType {
    HELLO(0x01),
    HELLO_ACK(0x02),
    PING(0x03),
    PONG(0x04),

    // Device / Data / PAN control
    STATUS_REQ(0x10),
    STATUS_RESP(0x11),
    PAN_ENABLE(0x12),
    PAN_DISABLE(0x13),
    PAN_STATUS(0x14),

    // SMS / Messaging
    SMS_SYNC_REQ(0x20),
    SMS_SYNC_RESP(0x21),
    SMS_SEND(0x22),
    SMS_SEND_RESULT(0x23),
    SMS_INCOMING(0x24),
    SMS_MARK_READ(0x25),

    // Contacts & Call Log
    CONTACTS_SYNC_REQ(0x30),
    CONTACTS_SYNC_RESP(0x31),
    CALL_LOG_SYNC_REQ(0x32),
    CALL_LOG_SYNC_RESP(0x33),

    // Telephony Call Signaling
    CALL_DIAL(0x40),
    CALL_ANSWER(0x41),
    CALL_HANGUP(0x42),
    CALL_DTMF(0x43),
    CALL_MUTE(0x44),
    CALL_STATE_EVENT(0x45),

    // Voice Audio Frames (Audio Channel)
    AUDIO_CONFIG(0x50),
    AUDIO_ADPCM_FRAME(0x51),
    AUDIO_PCM_FRAME(0x52),
    AUDIO_STOP(0x53),

    // IPv4 Data Tunnel (Data Channel)
    TUN_IP_PACKET(0x60),
    TUN_KEEPALIVE(0x61),

    // Wi-Fi data fast-path handshake (Control channel). Moved off 0x61 to avoid
    // the TUN_KEEPALIVE collision; this is a clean block above the TUN range.
    WIFI_REQUEST(0x70),    // S26 -> Flip4: {"sta_mac": "..."} request a Wi-Fi session
    WIFI_PROVISION(0x71),  // Flip4 -> S26: {"ssid","psk","gw","prefix","dns"[,"relayPort"]}
    WIFI_TEARDOWN(0x72);   // Flip4 -> S26: {} AP going down, revert to BT TUN

    public final int code;

    PacketType(int code) {
        this.code = code;
    }

    public static PacketType fromCode(int code) {
        for (PacketType t : values()) {
            if (t.code == (code & 0xFF)) {
                return t;
            }
        }
        return null;
    }
}
