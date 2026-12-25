/*
 * adpcm.h — 4-bit IMA-ADPCM, byte-for-byte port of shared/.../ImaAdpcmCodec.java.
 * Frame: [2B predictor LE][1B stepIndex&0x7F][1B reserved=0][packed nibbles].
 * 320 PCM samples (640B) -> 164B. Encoder carries stepIndex across frames; decoder
 * is self-contained per frame (reads predictor+stepIndex from the header).
 * Build the self-test: clang -DADPCM_SELFTEST -o t adpcm.h && ./t
 */
#ifndef ADPCM_H
#define ADPCM_H
#include <stdint.h>

static const int ADP_STEP[89] = {
    7,8,9,10,11,12,13,14,16,17,19,21,23,25,28,31,34,37,41,45,50,55,60,66,73,80,88,
    97,107,118,130,143,157,173,190,209,230,253,279,307,337,371,408,449,494,544,598,
    658,724,796,876,963,1060,1166,1282,1411,1552,1707,1878,2066,2272,2499,2749,3024,
    3327,3660,4026,4428,4871,5358,5894,6484,7132,7845,8630,9493,10442,11487,12635,
    13899,15289,16818,18500,20350,22385,24623,27086,29794,32767 };
static const int ADP_IDX[16] = { -1,-1,-1,-1,2,4,6,8,-1,-1,-1,-1,2,4,6,8 };

static int adp_clamp16(int v){ return v>32767?32767:(v<-32768?-32768:v); }
static int adp_clampstep(int i){ return i<0?0:(i>88?88:i); }
static int adp_rdLE(const uint8_t *b,int o){ return (int16_t)(b[o]|(b[o+1]<<8)); }

typedef struct { int stepIndex; } adpcm_enc;

/* Encode len/2 PCM16 samples at pcm -> out. Returns encoded byte count (4 + ceil((n-1)/2)). */
static int adpcm_encode(adpcm_enc *e, const uint8_t *pcm, int len, uint8_t *out) {
    int n = len / 2;
    if (n <= 0) return 0;
    int first = adp_rdLE(pcm, 0);
    int predictor = first;
    int stepIndex = e->stepIndex;
    if (stepIndex == 0 && n > 1) {
        int d = adp_rdLE(pcm, 2) - first; if (d < 0) d = -d; d /= 2;
        while (stepIndex < 88 && ADP_STEP[stepIndex] < d) stepIndex++;
    }
    out[0] = first & 0xFF; out[1] = (first >> 8) & 0xFF;
    out[2] = stepIndex & 0x7F; out[3] = 0;
    int oi = 4, high = 0, packed = 0;
    for (int i = 1; i < n; i++) {
        int sample = adp_rdLE(pcm, i*2);
        int step = ADP_STEP[stepIndex];
        int diff = sample - predictor;
        int nib = 0;
        if (diff < 0) { nib = 8; diff = -diff; }
        int mask = 4, ts = step;
        for (int bit = 0; bit < 3; bit++) {
            if (diff >= ts) { nib |= mask; diff -= ts; }
            ts >>= 1; mask >>= 1;
        }
        int dq = step >> 3;
        if (nib & 4) dq += step;
        if (nib & 2) dq += step >> 1;
        if (nib & 1) dq += step >> 2;
        predictor = adp_clamp16(predictor + ((nib & 8) ? -dq : dq));
        stepIndex = adp_clampstep(stepIndex + ADP_IDX[nib]);
        if (!high) { packed = nib & 0x0F; high = 1; }
        else { packed |= (nib & 0x0F) << 4; out[oi++] = packed; high = 0; }
    }
    if (high) out[oi++] = packed;
    e->stepIndex = stepIndex;
    return oi;
}

/* Decode one frame -> pcm (LE). expSamples>0 caps output. Returns sample count. */
static int adpcm_decode(const uint8_t *in, int inlen, uint8_t *pcm, int expSamples) {
    if (inlen < 4) return 0;
    int predictor = (int16_t)(in[0] | (in[1] << 8));
    int stepIndex = adp_clampstep(in[2] & 0x7F);
    int maxS = 1 + (inlen - 4) * 2;
    int n = (expSamples > 0 && expSamples < maxS) ? expSamples : maxS;
    pcm[0] = predictor & 0xFF; pcm[1] = (predictor >> 8) & 0xFF;
    int ii = 4, high = 0, cur = 0;
    for (int i = 1; i < n; i++) {
        int nib;
        if (!high) { cur = in[ii++]; nib = cur & 0x0F; high = 1; }
        else { nib = (cur >> 4) & 0x0F; high = 0; }
        int step = ADP_STEP[stepIndex];
        int dq = step >> 3;
        if (nib & 4) dq += step;
        if (nib & 2) dq += step >> 1;
        if (nib & 1) dq += step >> 2;
        predictor = adp_clamp16(predictor + ((nib & 8) ? -dq : dq));
        stepIndex = adp_clampstep(stepIndex + ADP_IDX[nib]);
        pcm[i*2] = predictor & 0xFF; pcm[i*2+1] = (predictor >> 8) & 0xFF;
    }
    return n;
}

#ifdef ADPCM_SELFTEST
#include <stdio.h>
#include <stdlib.h>
#include <math.h>
int main(void) {
    enum { N = 320 };
    uint8_t pcm[N*2], enc[200], dec[N*2];
    /* 400 Hz sine @ 16 kHz, a signal ADPCM tracks well */
    for (int i = 0; i < N; i++) {
        int s = (int)(12000.0 * sin(2*M_PI*400.0*i/16000.0));
        pcm[i*2] = s & 0xFF; pcm[i*2+1] = (s >> 8) & 0xFF;
    }
    adpcm_enc e = {0};
    int el = adpcm_encode(&e, pcm, sizeof pcm, enc);
    if (el != 164) { printf("FAIL enc len=%d (want 164)\n", el); return 1; }
    int ns = adpcm_decode(enc, el, dec, N);
    if (ns != N) { printf("FAIL dec n=%d\n", ns); return 1; }
    if (dec[0] != pcm[0] || dec[1] != pcm[1]) { printf("FAIL first sample not exact\n"); return 1; }
    double se = 0; int peak = 0;
    for (int i = 0; i < N; i++) {
        int a = (int16_t)(pcm[i*2]|(pcm[i*2+1]<<8));
        int b = (int16_t)(dec[i*2]|(dec[i*2+1]<<8));
        se += (double)(a-b)*(a-b); if (abs(a-b) > peak) peak = abs(a-b);
    }
    double rms = sqrt(se/N);
    printf("OK enc=%d rms_err=%.1f peak_err=%d (signal amp 12000)\n", el, rms, peak);
    /* ADPCM on a clean sine should track within a few % of amplitude */
    if (rms > 600) { printf("FAIL rms too high\n"); return 1; }
    return 0;
}
#endif
#endif
