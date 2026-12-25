package com.flip4bridge.flip4.rootdaemon;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.util.Log;

import com.flip4bridge.shared.BridgeConstants;

import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Root-privileged cellular call audio capture & uplink injection bridge.
 *
 * Strategy:
 *   1. Runs as uid=0 with permissive SELinux so AudioRecord(VOICE_CALL / VOICE_DOWNLINK)
 *      can capture downlink call audio without signature permission blocks.
 *   2. Optionally executes Qualcomm tinymix commands from /data/local/tmp/flip4-audio-route.conf
 *      (populated using scripts/probe-flip4.ps1) if hardware mixer routing is needed on pitti_32go.
 *   3. Exchanges 20 ms 16 kHz mono PCM frames (640 bytes) over localabstract:flip4_root_bridge_audio
 *      with :flip4-host.
 */
public final class RootAudioBridge {
    private static final String TAG = "RootAudioBridge";
    private static final File MIXER_CONF = new File("/data/local/tmp/flip4-audio-route.conf");

    private final String socketName;
    private final AtomicBoolean active = new AtomicBoolean(false);
    private volatile LocalSocket currentClient;
    private volatile DataOutputStream clientOut;

    private Thread captureThread;
    private Thread playbackThread;

    public RootAudioBridge(String socketName) {
        this.socketName = socketName;
    }

    public void serveLoop() {
        try (LocalServerSocket server = new LocalServerSocket(socketName)) {
            while (true) {
                LocalSocket sock = server.accept();
                if (currentClient != null) {
                    try { currentClient.close(); } catch (IOException ignored) {}
                }
                currentClient = sock;
                clientOut = new DataOutputStream(sock.getOutputStream());
                startUplinkReader(sock);
            }
        } catch (Throwable t) {
            Log.e(TAG, "Audio server loop failed", t);
        }
    }

    public synchronized void startCaptureAndPlayback() {
        if (active.getAndSet(true)) return;
        applyMixerPreset("START");

        captureThread = new Thread(this::runDownlinkCapture, "Flip4DownlinkCap");
        captureThread.setPriority(Thread.MAX_PRIORITY);
        captureThread.start();
    }

    public synchronized void stopCaptureAndPlayback() {
        if (!active.getAndSet(false)) return;
        applyMixerPreset("STOP");
        if (captureThread != null) {
            captureThread.interrupt();
            captureThread = null;
        }
    }

    private void runDownlinkCapture() {
        int rate = BridgeConstants.AUDIO_SAMPLE_RATE;
        int frameBytes = BridgeConstants.AUDIO_PCM_FRAME_BYTES;
        int minBuf = AudioRecord.getMinBufferSize(
                rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int bufSize = Math.max(minBuf, frameBytes * 8);

        // Try VOICE_DOWNLINK (3) first, then VOICE_CALL (4), then MIC (1) fallback
        int[] sources = new int[] {
                MediaRecorder.AudioSource.VOICE_DOWNLINK,
                MediaRecorder.AudioSource.VOICE_CALL,
                MediaRecorder.AudioSource.VOICE_COMMUNICATION
        };

        AudioRecord recorder = null;
        for (int src : sources) {
            try {
                AudioRecord candidate = new AudioRecord(
                        src, rate, AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT, bufSize
                );
                if (candidate.getState() == AudioRecord.STATE_INITIALIZED) {
                    recorder = candidate;
                    Log.i(TAG, "Initialized AudioRecord with source=" + src);
                    break;
                }
                candidate.release();
            } catch (Throwable t) {
                Log.w(TAG, "AudioRecord source " + src + " failed: " + t.getMessage());
            }
        }

        if (recorder == null) {
            Log.e(TAG, "No AudioRecord source initialized");
            return;
        }

        byte[] frame = new byte[frameBytes];
        try {
            recorder.startRecording();
            while (active.get() && !Thread.currentThread().isInterrupted()) {
                int read = recorder.read(frame, 0, frame.length, AudioRecord.READ_BLOCKING);
                if (read > 0) {
                    DataOutputStream out = clientOut;
                    if (out != null) {
                        synchronized (out) {
                            out.writeInt(read);
                            out.write(frame, 0, read);
                            out.flush();
                        }
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Downlink capture stopped", t);
        } finally {
            try { recorder.stop(); } catch (Throwable ignored) {}
            recorder.release();
        }
    }

    private void startUplinkReader(LocalSocket sock) {
        if (playbackThread != null) {
            playbackThread.interrupt();
        }
        playbackThread = new Thread(() -> {
            int rate = BridgeConstants.AUDIO_SAMPLE_RATE;
            int minBuf = AudioTrack.getMinBufferSize(
                    rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
            AudioTrack track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setSampleRate(rate)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build())
                    .setBufferSizeInBytes(Math.max(minBuf, BridgeConstants.AUDIO_PCM_FRAME_BYTES * 8))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
            try (DataInputStream in = new DataInputStream(sock.getInputStream())) {
                track.play();
                while (!Thread.currentThread().isInterrupted()) {
                    int len = in.readInt();
                    if (len <= 0 || len > 16384) break;
                    byte[] pcm = new byte[len];
                    in.readFully(pcm);
                    if (active.get()) {
                        track.write(pcm, 0, len);
                    }
                }
            } catch (EOFException ignored) {
            } catch (Throwable t) {
                Log.w(TAG, "Uplink audio reader ended", t);
            } finally {
                try { track.stop(); } catch (Throwable ignored) {}
                track.release();
            }
        }, "Flip4UplinkPlay");
        playbackThread.setPriority(Thread.MAX_PRIORITY);
        playbackThread.start();
    }

    private void applyMixerPreset(String phase) {
        if (!MIXER_CONF.exists()) return;
        try (BufferedReader br = new BufferedReader(new FileReader(MIXER_CONF))) {
            String line;
            String prefix = phase + ":";
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (line.startsWith(prefix)) {
                    String cmd = line.substring(prefix.length()).trim();
                    RootDaemonMain.runShell(cmd);
                }
            }
        } catch (IOException e) {
            Log.w(TAG, "Failed applying mixer preset", e);
        }
    }
}
