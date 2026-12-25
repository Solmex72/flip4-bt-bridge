/* pal-voicetest.c - prove the Qualcomm PAL voice-call tap on this device.
 *
 * Run DURING a live call, as root. dlopen()s /vendor/lib/libpalclient.so
 * (C ABI) - no link-time dependency, same pattern flip4-audio uses for tinyalsa.
 *
 *   cap  <out.wav> [rate] [dir] [devid] [seconds]
 *        open PAL_STREAM_VOICE_CALL_RECORD, read the call to a WAV.
 *        dir: 1=uplink(near) 2=downlink(far, default) 3=both.
 *        devid default 34 (PAL_DEVICE_IN_PROXY). rate default 48000. seconds 5.
 *   play <in.wav> [rate] [devid]
 *        open PAL_STREAM_VOICE_CALL_MUSIC, write a 16-bit-mono WAV into the
 *        call uplink. devid default 16 (PAL_DEVICE_OUT_PROXY).
 *
 * rate / dir / devid are CALIBRATION KNOBS - the live call tells us the real
 * values. Try the defaults first; if silent, sweep rate {48000,16000} and the
 * device/dir. A non-zero pal_stream_* return is printed with its code.
 *
 * ponytail: proof-of-concept only (fixed WAV, blocking loop). If it captures
 * far-end audio, fold PAL into flip4-audio's socket pipeline; don't grow this.
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <unistd.h>
#include <dlfcn.h>
#include "pal_min.h"

static void *L;
static fn_pal_init         p_init;
static fn_pal_deinit       p_deinit;
static fn_pal_stream_open  p_open;
static fn_pal_stream_close p_close;
static fn_pal_stream_start p_start;
static fn_pal_stream_stop  p_stop;
static fn_pal_stream_read  p_read;
static fn_pal_stream_write p_write;

#define SYM(v, n) do { \
    *(void **)(&v) = dlsym(L, n); \
    if (!v) { fprintf(stderr, "dlsym %s failed\n", n); return 1; } \
} while (0)

static int load_pal(void) {
    L = dlopen("libpalclient.so", RTLD_NOW);
    if (!L) L = dlopen("/vendor/lib/libpalclient.so", RTLD_NOW);
    if (!L) { fprintf(stderr, "dlopen libpalclient: %s\n", dlerror()); return 1; }
    SYM(p_init, "pal_init"); SYM(p_deinit, "pal_deinit");
    SYM(p_open, "pal_stream_open"); SYM(p_close, "pal_stream_close");
    SYM(p_start, "pal_stream_start"); SYM(p_stop, "pal_stream_stop");
    SYM(p_read, "pal_stream_read"); SYM(p_write, "pal_stream_write");
    return 0;
}

/* 16-bit mono PCM WAV helpers */
#pragma pack(push, 1)
struct wavhdr {
    char riff[4]; uint32_t riff_sz; char wave[4];
    char fmt[4]; uint32_t fmt_sz; uint16_t afmt, ch;
    uint32_t rate, byterate; uint16_t blockalign, bits;
    char data[4]; uint32_t data_sz;
};
#pragma pack(pop)

static void wav_write_hdr(FILE *f, uint32_t rate, uint32_t data_sz) {
    struct wavhdr h;
    memcpy(h.riff, "RIFF", 4); h.riff_sz = 36 + data_sz; memcpy(h.wave, "WAVE", 4);
    memcpy(h.fmt, "fmt ", 4); h.fmt_sz = 16; h.afmt = 1; h.ch = 1;
    h.rate = rate; h.bits = 16; h.blockalign = 2; h.byterate = rate * 2;
    memcpy(h.data, "data", 4); h.data_sz = data_sz;
    fseek(f, 0, SEEK_SET); fwrite(&h, sizeof h, 1, f);
}

static void cfg_pcm(struct pal_media_config *c, uint32_t rate) {
    c->sample_rate = rate; c->bit_width = 16; c->aud_fmt_id = PAL_AUDIO_FMT_PCM_S16_LE;
    c->ch_info.channels = 1; c->ch_info.ch_map[0] = 1; /* 1 = front-left */
}

static int do_cap(const char *path, uint32_t rate, int dir, int devid, int secs) {
    struct pal_stream_attributes attr; struct pal_device dev;
    pal_stream_handle_t *h = NULL; int rc;

    memset(&attr, 0, sizeof attr);
    attr.type = PAL_STREAM_VOICE_CALL_RECORD;
    attr.direction = PAL_AUDIO_INPUT;
    attr.info.voice_rec_info.version = 0;
    attr.info.voice_rec_info.size = sizeof(struct pal_voice_record_info);
    attr.info.voice_rec_info.record_direction = dir;
    cfg_pcm(&attr.in_media_config, rate);
    cfg_pcm(&attr.out_media_config, rate);

    memset(&dev, 0, sizeof dev);
    dev.id = devid;
    cfg_pcm(&dev.config, rate);

    rc = p_open(&attr, 1, &dev, 0, NULL, NULL, 0, &h);
    if (rc || !h) { fprintf(stderr, "pal_stream_open(RECORD) rc=%d h=%p\n", rc, (void *)h); return 1; }
    printf("opened VOICE_CALL_RECORD dir=%d dev=%d rate=%u\n", dir, devid, rate);

    rc = p_start(h);
    if (rc) { fprintf(stderr, "pal_stream_start rc=%d\n", rc); p_close(h); return 1; }

    FILE *f = fopen(path, "wb");
    if (!f) { perror("fopen"); p_stop(h); p_close(h); return 1; }
    wav_write_hdr(f, rate, 0);  /* placeholder */

    uint32_t frame = (rate / 50) * 2;          /* 20 ms, bytes */
    uint8_t *pcm = malloc(frame);
    uint32_t total = 0, want = rate * 2 * (uint32_t)secs;
    long nonzero = 0, maxabs = 0;
    while (total < want) {
        struct pal_buffer b; memset(&b, 0, sizeof b);
        b.buffer = pcm; b.size = frame;
        ssize_t n = p_read(h, &b);
        if (n <= 0) { fprintf(stderr, "pal_stream_read rc=%zd (total=%u)\n", n, total); break; }
        fwrite(pcm, 1, (size_t)n, f); total += (uint32_t)n;
        for (ssize_t i = 0; i + 1 < n; i += 2) {   /* signal check */
            int16_t s = (int16_t)(pcm[i] | (pcm[i + 1] << 8));
            if (s) nonzero++;
            long a = s < 0 ? -s : s; if (a > maxabs) maxabs = a;
        }
    }
    wav_write_hdr(f, rate, total); fclose(f); free(pcm);
    p_stop(h); p_close(h);
    printf("captured %u bytes -> %s  (nonzero samples=%ld, peak=%ld)\n",
           total, path, nonzero, maxabs);
    printf(nonzero ? "RESULT: audio PRESENT\n" : "RESULT: SILENT (no signal on this dir/dev/rate)\n");
    return 0;
}

static int do_play(const char *path, uint32_t rate, int devid) {
    struct pal_stream_attributes attr; struct pal_device dev;
    pal_stream_handle_t *h = NULL; int rc;

    FILE *f = fopen(path, "rb");
    if (!f) { perror("fopen"); return 1; }
    struct wavhdr wh; if (fread(&wh, sizeof wh, 1, f) != 1) { fprintf(stderr, "bad wav\n"); fclose(f); return 1; }
    if (wh.rate) rate = wh.rate;

    memset(&attr, 0, sizeof attr);
    attr.type = PAL_STREAM_VOICE_CALL_MUSIC;
    attr.direction = PAL_AUDIO_OUTPUT;
    cfg_pcm(&attr.in_media_config, rate);
    cfg_pcm(&attr.out_media_config, rate);

    memset(&dev, 0, sizeof dev);
    dev.id = devid;
    cfg_pcm(&dev.config, rate);

    rc = p_open(&attr, 1, &dev, 0, NULL, NULL, 0, &h);
    if (rc || !h) { fprintf(stderr, "pal_stream_open(MUSIC) rc=%d h=%p\n", rc, (void *)h); fclose(f); return 1; }
    printf("opened VOICE_CALL_MUSIC dev=%d rate=%u\n", devid, rate);
    rc = p_start(h);
    if (rc) { fprintf(stderr, "pal_stream_start rc=%d\n", rc); p_close(h); fclose(f); return 1; }

    uint32_t frame = (rate / 50) * 2;
    uint8_t *pcm = malloc(frame); size_t n; uint32_t total = 0;
    while ((n = fread(pcm, 1, frame, f)) > 0) {
        struct pal_buffer b; memset(&b, 0, sizeof b);
        b.buffer = pcm; b.size = n;
        ssize_t w = p_write(h, &b);
        if (w < 0) { fprintf(stderr, "pal_stream_write rc=%zd\n", w); break; }
        total += (uint32_t)n;
    }
    free(pcm); fclose(f);
    p_stop(h); p_close(h);
    printf("played %u bytes into uplink\n", total);
    return 0;
}

int main(int argc, char **argv) {
    if (argc < 3) {
        fprintf(stderr,
            "usage: %s cap  <out.wav> [rate=48000] [dir=2] [devid=34] [secs=5]\n"
            "       %s play <in.wav>  [rate=48000] [devid=16]\n", argv[0], argv[0]);
        return 2;
    }
    if (load_pal()) return 1;
    int rc = p_init();
    if (rc) { fprintf(stderr, "pal_init rc=%d\n", rc); return 1; }

    int ret;
    if (!strcmp(argv[1], "cap")) {
        uint32_t rate = argc > 3 ? (uint32_t)atoi(argv[3]) : 48000;
        int dir   = argc > 4 ? atoi(argv[4]) : 2;
        int devid = argc > 5 ? atoi(argv[5]) : 34;
        int secs  = argc > 6 ? atoi(argv[6]) : 5;
        ret = do_cap(argv[2], rate, dir, devid, secs);
    } else if (!strcmp(argv[1], "play")) {
        uint32_t rate = argc > 3 ? (uint32_t)atoi(argv[3]) : 48000;
        int devid = argc > 4 ? atoi(argv[4]) : 16;
        ret = do_play(argv[2], rate, devid);
    } else {
        fprintf(stderr, "unknown mode '%s'\n", argv[1]); ret = 2;
    }
    p_deinit();
    return ret;
}
