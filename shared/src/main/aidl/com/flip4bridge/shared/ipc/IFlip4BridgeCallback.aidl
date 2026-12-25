package com.flip4bridge.shared.ipc;

/**
 * Callback interface registered by :s26-phone and :s26-messages on :s26-link.
 */
oneway interface IFlip4BridgeCallback {
    void onConnectionStateChanged(boolean connected, String deviceName, String deviceAddress);
    void onStatusUpdated(String statusJson);

    // SMS events (JSON payloads)
    void onSmsSync(String smsListJson);
    void onSmsIncoming(String smsJson);
    void onSmsSendResult(String requestId, boolean success, String errorMessage);

    // Contacts / Call Log events (JSON payloads)
    void onContactsSync(String contactsJson);
    void onCallLogSync(String callLogJson);

    // Telephony Call events (JSON payloads)
    void onCallStateChanged(String callStateJson);

    // Downlink voice audio from Flip 4 cellular call (16 kHz mono 16-bit PCM)
    void onDownlinkPcmAudio(in byte[] pcmBytes);
}
