package com.flip4bridge.shared.ipc;

import com.flip4bridge.shared.ipc.IFlip4BridgeCallback;

/**
 * Bound AIDL interface exposed by :s26-link (BtLinkService) to custom APKs on Samsung S26+
 * such as :s26-phone and :s26-messages.
 */
interface IFlip4Bridge {
    boolean isConnected();
    String getConnectedDeviceName();
    String getConnectedDeviceAddress();
    String getLastStatusJson();

    void registerCallback(IFlip4BridgeCallback callback);
    void unregisterCallback(IFlip4BridgeCallback callback);

    // Messaging
    void requestSmsSync(int limit);
    void sendSms(String requestId, String address, String body);
    void markThreadRead(long threadId, String address);

    // Contacts & Call Log
    void requestContactsSync();
    void requestCallLogSync(int limit);

    // Phone Calls
    void dialCall(String callId, String number);
    void answerCall(String callId);
    void hangupCall(String callId);
    void sendDtmf(String callId, String digit);
    void setCallMuted(boolean muted);

    // Voice Audio Frames (16 kHz PCM bytes, 640 bytes per 20ms frame)
    void sendUplinkPcmAudio(in byte[] pcmBytes);

    // Data Sharing (Native BT PAN + VPN Tunnel toggle)
    void setPanTetheringEnabled(boolean enabled);
    void setVpnTunnelEnabled(boolean enabled);
    boolean isVpnTunnelEnabled();
}
