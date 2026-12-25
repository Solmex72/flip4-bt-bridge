package com.flip4bridge.flip4.rootdaemon;

import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Process;
import android.util.Log;

import com.flip4bridge.shared.BridgeConstants;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Entry point launched via `app_process` under `adb root` (uid=0, SELinux permissive):
 *   CLASSPATH=/data/local/tmp/flip4-root-daemon.apk app_process /system/bin \
 *       com.flip4bridge.flip4.rootdaemon.RootDaemonMain
 *
 * Exposes local abstract sockets so :flip4-host can perform root/privileged actions
 * without needing a `su` binary installed.
 */
public final class RootDaemonMain {
    private static final String TAG = "Flip4RootDaemon";
    private static final String AUDIO_SOCKET = BridgeConstants.ROOT_SOCKET_NAME + "_audio";
    private static final String DATA_SOCKET  = BridgeConstants.ROOT_SOCKET_NAME + "_data";

    private static final ExecutorService EXEC = Executors.newCachedThreadPool();
    private static final RootAudioBridge AUDIO_BRIDGE = new RootAudioBridge(AUDIO_SOCKET);
    private static final PacketProxyEngine DATA_PROXY = new PacketProxyEngine(DATA_SOCKET);

    public static void main(String[] args) {
        System.out.println("Flip4RootDaemon starting as uid=" + Process.myUid() + " pid=" + Process.myPid());
        Log.i(TAG, "Starting Flip4RootDaemon uid=" + Process.myUid());

        // Start audio & data socket servers in background threads
        EXEC.submit(AUDIO_BRIDGE::serveLoop);
        EXEC.submit(DATA_PROXY::serveLoop);

        // Control command socket
        try (LocalServerSocket server = new LocalServerSocket(BridgeConstants.ROOT_SOCKET_NAME)) {
            System.out.println("Listening on localabstract:" + BridgeConstants.ROOT_SOCKET_NAME);
            while (true) {
                LocalSocket client = server.accept();
                EXEC.submit(() -> handleControlClient(client));
            }
        } catch (Throwable t) {
            t.printStackTrace();
            System.exit(1);
        }
    }

    private static void handleControlClient(LocalSocket client) {
        try (LocalSocket sock = client;
             BufferedReader reader = new BufferedReader(
                     new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
             BufferedWriter writer = new BufferedWriter(
                     new OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String resp = dispatchCommand(line.trim());
                writer.write(resp);
                writer.write('\n');
                writer.flush();
            }
        } catch (Exception e) {
            Log.w(TAG, "Control client disconnected", e);
        }
    }

    private static String dispatchCommand(String line) {
        try {
            JSONObject req = new JSONObject(line);
            String cmd = req.optString("cmd", "");
            JSONObject out = new JSONObject();
            out.put("ok", true);

            switch (cmd) {
                case "PING":
                    out.put("uid", Process.myUid());
                    out.put("pid", Process.myPid());
                    break;

                case "SET_BT_PAN": {
                    boolean enable = req.optBoolean("enabled", false);
                    String msg = configureBluetoothPan(enable);
                    out.put("detail", msg);
                    break;
                }

                case "AUDIO_START": {
                    AUDIO_BRIDGE.startCaptureAndPlayback();
                    out.put("detail", "audio_started");
                    break;
                }

                case "AUDIO_STOP": {
                    AUDIO_BRIDGE.stopCaptureAndPlayback();
                    out.put("detail", "audio_stopped");
                    break;
                }

                case "MUTE_LOCAL_CALL": {
                    boolean mute = req.optBoolean("muted", true);
                    runShell(mute
                            ? "cmd media_session volume --stream 0 --set 0; service call audio 15 i32 0 i32 1"
                            : "cmd media_session volume --stream 0 --set 5");
                    out.put("detail", "local_call_muted=" + mute);
                    break;
                }

                case "TELECOM_CALL": {
                    String action = req.optString("action", "");
                    String arg = req.optString("arg", "");
                    String res = handleTelecomShell(action, arg);
                    out.put("detail", res);
                    break;
                }

                case "SHELL": {
                    String shellCmd = req.optString("shell", "");
                    out.put("detail", runShell(shellCmd));
                    break;
                }

                default:
                    out.put("ok", false);
                    out.put("error", "Unknown command: " + cmd);
                    break;
            }
            return out.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(t.getMessage())) + "}";
        }
    }

    private static String configureBluetoothPan(boolean enable) {
        StringBuilder log = new StringBuilder();
        if (enable) {
            log.append(runShell("settings put global tether_dun_required 0; setprop net.tethering.noprovisioning true"));
            // Android 14 Tethering shell command + BluetoothPan fallback
            log.append("\n").append(runShell("cmd tethering start bluetooth || service call connectivity 33 i32 2"));
        } else {
            log.append(runShell("cmd tethering stop bluetooth"));
        }
        return log.toString().trim();
    }

    private static String handleTelecomShell(String action, String arg) {
        switch (action) {
            case "ANSWER":
                return runShell("input keyevent KEYCODE_CALL");
            case "HANGUP":
                return runShell("input keyevent KEYCODE_ENDCALL");
            case "DIAL":
                String sanitized = arg.replaceAll("[^0-9+*#]", "");
                return runShell("am start -a android.intent.action.CALL -d tel:" + sanitized);
            default:
                return "unsupported";
        }
    }

    static String runShell(String cmd) {
        if (cmd == null || cmd.isEmpty()) return "";
        try {
            java.lang.Process p = new ProcessBuilder("/system/bin/sh", "-c", cmd)
                    .redirectErrorStream(true)
                    .start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String l;
                while ((l = br.readLine()) != null) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(l);
                }
            }
            int rc = p.waitFor();
            return "[rc=" + rc + "] " + sb;
        } catch (Exception e) {
            return "[err] " + e.getMessage();
        }
    }

    static boolean hasCustomAudioConfig() {
        return new File("/data/local/tmp/flip4-audio-route.conf").exists();
    }
}
