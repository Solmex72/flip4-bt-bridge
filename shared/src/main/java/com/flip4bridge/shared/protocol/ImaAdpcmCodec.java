package com.flip4bridge.shared.protocol;

/**
 * Stateful/frame-based 4-bit IMA-ADPCM codec for 16-bit signed mono PCM.
 * Encodes 320 PCM samples (20 ms @ 16 kHz = 640 bytes) into 164 bytes:
 *   [2B initial predictor (LE)] [1B stepIndex] [1B reserved] [160B packed nibbles]
 * Bandwidth over Bluetooth RFCOMM drops from 256 kbps to 65.6 kbps.
 */
public final class ImaAdpcmCodec {
    private static final int[] STEP_TABLE = {
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17,
        19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
        50, 55, 60, 66, 73, 80, 88, 97, 107, 118,
        130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
        337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
        876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
        2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358,
        5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
        15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
    };

    private static final int[] INDEX_TABLE = {
        -1, -1, -1, -1, 2, 4, 6, 8,
        -1, -1, -1, -1, 2, 4, 6, 8
    };

    private int encStepIndex = 0;

    public byte[] encodePcm16(byte[] pcmBytes, int offset, int length) {
        int sampleCount = length / 2;
        if (sampleCount <= 0) return new byte[0];

        short firstSample = readShortLE(pcmBytes, offset);
        int predictor = firstSample;
        int stepIndex = encStepIndex;
        if (stepIndex == 0 && sampleCount > 1) {
            int initialDelta = Math.abs(readShortLE(pcmBytes, offset + 2) - firstSample) / 2;
            while (stepIndex < STEP_TABLE.length - 1 && STEP_TABLE[stepIndex] < initialDelta) {
                stepIndex++;
            }
        }

        int encodedSamples = sampleCount - 1;
        int nibbleBytes = (encodedSamples + 1) / 2;
        byte[] out = new byte[4 + nibbleBytes];

        out[0] = (byte) (firstSample & 0xFF);
        out[1] = (byte) ((firstSample >> 8) & 0xFF);
        out[2] = (byte) (stepIndex & 0x7F);
        out[3] = 0;

        int outIdx = 4;
        boolean highNibble = false;
        int packedByte = 0;

        for (int i = 1; i < sampleCount; i++) {
            int sample = readShortLE(pcmBytes, offset + i * 2);
            int step = STEP_TABLE[stepIndex];
            int diff = sample - predictor;
            int nibble = 0;
            if (diff < 0) {
                nibble = 8;
                diff = -diff;
            }
            int mask = 4;
            int tempStep = step;
            for (int bit = 0; bit < 3; bit++) {
                if (diff >= tempStep) {
                    nibble |= mask;
                    diff -= tempStep;
                }
                tempStep >>= 1;
                mask >>= 1;
            }

            int diffQ = step >> 3;
            if ((nibble & 4) != 0) diffQ += step;
            if ((nibble & 2) != 0) diffQ += (step >> 1);
            if ((nibble & 1) != 0) diffQ += (step >> 2);
            if ((nibble & 8) != 0) predictor -= diffQ;
            else predictor += diffQ;

            predictor = clamp16(predictor);
            stepIndex = clampStep(stepIndex + INDEX_TABLE[nibble]);

            if (!highNibble) {
                packedByte = nibble & 0x0F;
                highNibble = true;
            } else {
                packedByte |= (nibble & 0x0F) << 4;
                out[outIdx++] = (byte) packedByte;
                highNibble = false;
            }
        }
        if (highNibble) {
            out[outIdx] = (byte) packedByte;
        }
        encStepIndex = stepIndex;
        return out;
    }

    public static byte[] decodeToPcm16(byte[] adpcm, int expectedSamples) {
        if (adpcm == null || adpcm.length < 4) return new byte[0];
        int predictor = (short) ((adpcm[0] & 0xFF) | (adpcm[1] << 8));
        int stepIndex = clampStep(adpcm[2] & 0x7F);

        int maxSamples = 1 + (adpcm.length - 4) * 2;
        int sampleCount = expectedSamples > 0 ? Math.min(expectedSamples, maxSamples) : maxSamples;
        byte[] pcm = new byte[sampleCount * 2];

        writeShortLE(pcm, 0, (short) predictor);

        int inIdx = 4;
        boolean highNibble = false;
        int currentByte = 0;

        for (int i = 1; i < sampleCount; i++) {
            int nibble;
            if (!highNibble) {
                currentByte = adpcm[inIdx++] & 0xFF;
                nibble = currentByte & 0x0F;
                highNibble = true;
            } else {
                nibble = (currentByte >> 4) & 0x0F;
                highNibble = false;
            }

            int step = STEP_TABLE[stepIndex];
            int diffQ = step >> 3;
            if ((nibble & 4) != 0) diffQ += step;
            if ((nibble & 2) != 0) diffQ += (step >> 1);
            if ((nibble & 1) != 0) diffQ += (step >> 2);
            if ((nibble & 8) != 0) predictor -= diffQ;
            else predictor += diffQ;

            predictor = clamp16(predictor);
            stepIndex = clampStep(stepIndex + INDEX_TABLE[nibble]);
            writeShortLE(pcm, i * 2, (short) predictor);
        }
        return pcm;
    }

    public void reset() {
        encStepIndex = 0;
    }

    private static short readShortLE(byte[] b, int off) {
        return (short) ((b[off] & 0xFF) | (b[off + 1] << 8));
    }

    private static void writeShortLE(byte[] b, int off, short v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >> 8) & 0xFF);
    }

    private static int clamp16(int v) {
        if (v > 32767) return 32767;
        if (v < -32768) return -32768;
        return v;
    }

    private static int clampStep(int idx) {
        if (idx < 0) return 0;
        if (idx > 88) return 88;
        return idx;
    }
}
