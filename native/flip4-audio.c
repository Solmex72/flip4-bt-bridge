/*
 * flip4-audio — Flip 4 (KaiOS, root) in-call voice audio bridge.
 *
 * btbridge raw-splices the RFCOMM Audio channel (UUID_AUDIO) to us on 127.0.0.1:8112.
 * Downlink (far end's voice) -> PAL VOICE_CALL_RECORD (dev 39 IN_TELEPHONY_RX, 48 kHz)
 *   -> downsample 48k->16k -> IMA-ADPCM -> PacketFrame(AUDIO_ADPCM_FRAME) -> S26+ speaker.
 * Uplink   (S26+ mic) -> PacketFrame -> decode -> upsample 16k->48k
 *   -> PAL VOICE_CALL_MUSIC (dev 16 OUT_PROXY) -> modem uplink, far end hears the S26+.
 *
 * AUDIO I/O is Qualcomm PAL (dlopen libpalclient.so — device's own lib, correct ABI).
 * PAL builds the voice routing graph internally; there is NO usable tinymix/AFE-proxy
 * mixer matrix on this AGM kernel (proven dead), so the old tinyalsa+route path is gone.
 *
 * PROVEN on a live call (2026-12-10): VOICE_CALL_RECORD dev=39 dir=2 rate=48000 captures
 * far-end audio (nonzero). dev 34 and 16 kHz are silent — hence 48 kHz + 3:1 downsample.
 * VOICE_CALL_MUSIC uplink injection (dev 16) is NOT yet proven; rate/dev are knobs below.
 *
 * CALIBRATION KNOBS (a LIVE CALL finalizes these): capDev, playDev, rate, dir — all argv.
 *
 * Build: armv7a-linux-androideabi21-clang -O2 -o flip4-audio flip4-audio.c
 * Run:   flip4-audio [capDev=39] [playDev=16] [rate=48000] [dir=2] [port=8112] [uplink=1]
 *        (as root; uplink defaults ON — pass 0 to disable S26->far-end injection)
 */
#define _GNU_SOURCE
#include <errno.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <time.h>
#include <sys/wait.h>
#include <dlfcn.h>
#include <sys/socket.h>
#include <netinet/in.h>
#include "pal_min.h"
#include "pframe.h"
#include "adpcm.h"

#define SR        16000
#define FRAME_S   320           /* samples per 20 ms frame @ 16 kHz */
#define FRAME_B   640           /* bytes per 16 kHz PCM frame */
/* Capture/playback run at 48 kHz (the only rate that carries voice on this device). */
#define CAP_S48   960           /* samples per 20 ms @ 48 kHz (= 3 * FRAME_S) */
#define CAP_B48   1920          /* bytes  per 20 ms @ 48 kHz */

/* ---- PAL client fn pointers (dlopen'd) ---- */
static fn_pal_init         p_init;
static fn_pal_deinit       p_deinit;
static fn_pal_stream_open  p_open;
static fn_pal_stream_close p_close;
static fn_pal_stream_start p_start;
static fn_pal_stream_stop  p_stop;
static fn_pal_stream_read  p_read;
static fn_pal_stream_write p_write;
static fn_pal_stream_set_buffer_size p_setbuf;   /* optional; NULL-safe */

static int g_capDev = 39, g_playDev = 16, g_rate = 48000, g_dir = 2, g_port = 8112;
/* Uplink (S26 mic -> far end) via VOICE_CALL_MUSIC. The SIGABRT that used to crash the
 * whole bridge was an undersized pal_buffer (see pal_min.h _device_tail) feeding garbage
 * to the service's Stream::write, now fixed; the playback FMQ is also sized via
 * pal_stream_set_buffer_size. ON by default; pass argv[6]=0 to disable if it misbehaves. */
static int g_uplink = 1;
static int g_client = -1;
static uint32_t g_seq = 0;
static volatile int g_running = 0;
static pal_stream_handle_t *g_cap, *g_play;
static pthread_mutex_t g_wmx = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t g_amx = PTHREAD_MUTEX_INITIALIZER;  /* serializes PAL stream open/close */
static volatile int g_cap_live = 0;                        /* call confirmed up (first good read) */
static pthread_t g_capth;
static volatile int g_ipc = 0, g_recycle = 0;   /* PAL IPC calls this worker; see IPC_RECYCLE */

static int load_pal(void) {
    void *L = dlopen("libpalclient.so", RTLD_NOW);
    if (!L) L = dlopen("/vendor/lib/libpalclient.so", RTLD_NOW);
    if (!L) { fprintf(stderr, "[audio] dlopen libpalclient: %s\n", dlerror()); return -1; }
    *(void **)&p_init   = dlsym(L, "pal_init");
    *(void **)&p_deinit = dlsym(L, "pal_deinit");
    *(void **)&p_open   = dlsym(L, "pal_stream_open");
    *(void **)&p_close  = dlsym(L, "pal_stream_close");
    *(void **)&p_start  = dlsym(L, "pal_stream_start");
    *(void **)&p_stop   = dlsym(L, "pal_stream_stop");
    *(void **)&p_read   = dlsym(L, "pal_stream_read");
    *(void **)&p_write  = dlsym(L, "pal_stream_write");
    *(void **)&p_setbuf = dlsym(L, "pal_stream_set_buffer_size");   /* optional */
    if (!p_init || !p_open || !p_read || !p_write || !p_close || !p_start || !p_stop) {
        fprintf(stderr, "[audio] missing PAL symbols\n"); return -1;
    }
    return 0;
}

static void cfg_pcm(struct pal_media_config *c, uint32_t rate) {
    c->sample_rate = rate; c->bit_width = 16; c->aud_fmt_id = PAL_AUDIO_FMT_PCM_S16_LE;
    c->ch_info.channels = 1; c->ch_info.ch_map[0] = 1;   /* front-left */
}

/* 48k<->16k, fixed 3:1 (CAP_S48 == 3*FRAME_S). ponytail: box-average down, linear-interp
 * up. Telephony voice is <4 kHz, well under 16k's 8 kHz Nyquist, so 3:1 decimation does
 * not alias audibly; swap in an FIR only if it buzzes. */
static void down48to16(const int16_t *in, int16_t *out, int out_n) {
    for (int i = 0; i < out_n; i++)
        out[i] = (int16_t)((in[3*i] + in[3*i+1] + in[3*i+2]) / 3);
}
static void up16to48(const int16_t *in, int in_n, int16_t *out) {
    for (int i = 0; i < in_n; i++) {
        int a = in[i], b = (i + 1 < in_n) ? in[i+1] : in[i];
        out[3*i]   = (int16_t)a;
        out[3*i+1] = (int16_t)((2*a + b) / 3);
        out[3*i+2] = (int16_t)((a + 2*b) / 3);
    }
}

/* Open a PAL voice stream. type=RECORD(capture) or MUSIC(playback). */
static pal_stream_handle_t *pal_voice_open(int record) {
    struct pal_stream_attributes attr; struct pal_device dev;
    pal_stream_handle_t *h = NULL;
    memset(&attr, 0, sizeof attr);
    attr.type      = record ? PAL_STREAM_VOICE_CALL_RECORD : PAL_STREAM_VOICE_CALL_MUSIC;
    attr.direction = record ? PAL_AUDIO_INPUT : PAL_AUDIO_OUTPUT;
    if (record) {
        attr.info.voice_rec_info.version = 0;
        attr.info.voice_rec_info.size = sizeof(struct pal_voice_record_info);
        attr.info.voice_rec_info.record_direction = g_dir;
    }
    cfg_pcm(&attr.in_media_config, g_rate);
    cfg_pcm(&attr.out_media_config, g_rate);
    memset(&dev, 0, sizeof dev);
    dev.id = record ? g_capDev : g_playDev;
    cfg_pcm(&dev.config, g_rate);
    int rc = p_open(&attr, 1, &dev, 0, NULL, NULL, 0, &h);
    if (rc || !h) { fprintf(stderr, "[audio] pal_open(%s) rc=%d\n", record ? "REC" : "MUSIC", rc); return NULL; }
    /* Playback (MUSIC) must size its write FMQ before start; capture does not. */
    if (!record && p_setbuf) {
        struct pal_buffer_config bc = { 4, CAP_B48, 0 };   /* count, size(bytes/write), meta */
        int brc = p_setbuf(h, &bc, &bc);                   /* both: dodges in/out naming */
        if (brc) fprintf(stderr, "[audio] set_buffer_size(MUSIC) rc=%d (continuing)\n", brc);
    }
    if ((rc = p_start(h))) { fprintf(stderr, "[audio] pal_start(%s) rc=%d\n", record ? "REC" : "MUSIC", rc); p_close(h); return NULL; }
    return h;
}

static int pal_read_full(pal_stream_handle_t *h, uint8_t *buf, int want) {
    int got = 0;
    while (got < want) {
        struct pal_buffer b; memset(&b, 0, sizeof b);
        b.buffer = buf + got; b.size = want - got;
        ssize_t n = p_read(h, &b); g_ipc++;
        if (n <= 0) return got ? got : (int)n;
        got += (int)n;
    }
    return got;
}

/* Flip4 self-silence. 2026-12-14: switching the EAR/AUX output mixers OFF mid-call killed
 * the WHOLE uplink (far end heard neither the S26 inject nor the Flip4's own mic); the only
 * in-call mixer difference from the working 12-09 call was EAR_MIXER Off. So the switches
 * stay as b2g sets them and we turn the shared EAR/AUX channel (RX2 -> INT2) down instead.
 * 12-10 note: RX2 volume 0 killed the S26 feed, so never 0 - VOL_LOW is the knob
 * (84 = 0 dB, 1 dB/step; 30 = -54 dB). */
#define VOL_CTL "RX_RX2 Digital Volume"
#define VOL_LOW 30
#define VOL_DEF 84
static int g_vol_sav = -1;
static int vol_get(void) {
    char line[256]; int v = -1;
    FILE *f = popen("/system/bin/tinymix \"" VOL_CTL "\" 2>/dev/null", "r"); if (!f) return -1;
    while (fgets(line, sizeof line, f)) { char *c = strchr(line, ':'); if (c) v = atoi(c + 1); }
    pclose(f); return v;
}
static void vol_set(int v) {
    char cmd[160]; snprintf(cmd, sizeof cmd, "/system/bin/tinymix \"%s\" %d >/dev/null 2>&1", VOL_CTL, v);
    int rc = system(cmd); (void)rc;             /* best-effort */
}
static void flip4_mute(void)      { vol_set(VOL_LOW); }
static void flip4_mute_save(void) { g_vol_sav = vol_get(); }
static void flip4_unmute(void)    { vol_set(g_vol_sav > VOL_LOW ? g_vol_sav : VOL_DEF); }
/* Parent-side recovery: a CRASHED worker never restores the volume. */
static void flip4_unmute_force(void) { vol_set(VOL_DEF); }

/* Open/close the PAL voice streams. Both run under g_amx so the uplink write
 * (play16, main thread) never touches a handle the capture thread is closing.
 * VOICE_CALL_RECORD open FAILS with no live call, so streams_up is a cheap retry. */
static void streams_up(void) {        /* g_amx held */
    if (!g_cap) g_cap = pal_voice_open(1);
    if (g_cap && g_uplink && !g_play) g_play = pal_voice_open(0);
}
/* b2g re-routes mid-call (speaker<->earpiece) and re-raises the amp switches after our
 * one-shot mute. Re-assert 1/s from THIS thread — never the capture thread (a fork there
 * clipped the audio). ponytail: popen tinymix 1/s; in-process tinyalsa if it ever costs. */
static pthread_t g_muteth;
static void *mute_thread(void *a) {
    (void)a;
    while (g_cap_live) {
        if (vol_get() != VOL_LOW && g_cap_live) { vol_set(VOL_LOW); fprintf(stderr, "[audio] re-lowered " VOL_CTL "\n"); }
        sleep(1);
    }
    return NULL;
}
/* PAL SERVER FD LEAK (measured 2026-12-14): vendor.qti.hardware.pal@1.0-impl dup()s the
 * pal_buffer's alloc fd on EVERY pal_stream_read/write and caches it per client, freeing them
 * only when the client process dies. A long-lived worker drove android.hardware.audio.service
 * to 18k fds (limit 32768 -> all Flip4 audio dies). So the worker never outlives one call, and
 * recycles itself mid-call before IPC_RECYCLE PAL calls; the parent respawns it on the same
 * socket. ponytail: ~100 calls/s -> a ~2 s gap every ~2 min of call; bigger PAL chunks if it grates. */
#define IPC_RECYCLE  12000
#define EXIT_RECYCLE 3
static void streams_down(void) {      /* g_amx held */
    int was = g_cap_live;
    g_cap_live = 0;                   /* stop the keeper BEFORE restoring, or it re-mutes */
    if (was) { pthread_join(g_muteth, NULL); if (!g_recycle) flip4_unmute(); }  /* recycle: stay muted */
    if (g_cap)  { p_stop(g_cap);  p_close(g_cap);  g_cap  = NULL; }
    if (g_play) { p_stop(g_play); p_close(g_play); g_play = NULL; }
}

/* The Flip4's OWN call state gates every PAL open. flip4-agent.js keeps this file present
 * only while a bridged call is connected/held. Without it we can't see call start/end:
 * VOICE_CALL_RECORD opens fine and reads ZERO-FILLED buffers with no call (never EINVAL),
 * the S26's OFFHOOK/AUDIO_START fires at DIAL time (before VoLTE media is up), and its
 * AUDIO_STOP doesn't reliably arrive — 2026-12-14 log: a stream held 45 min of zeros past
 * call-end, squatting the voice path so later calls rang/dropped, and pre-connect opens
 * aborted in pal_stream_write (FAILED_TRANSACTION) in a 1/s respawn storm. */
static int tone_on(void);
static void tone_frame(void);
#define CALL_FLAG "/data/local/tmp/flip4-call.active"
static int call_active(void) { return access(CALL_FLAG, F_OK) == 0; }

/* downlink: PAL capture @48k -> downsample -> ADPCM -> S26+.
 * Loops per call: wait (stat only, no PAL) for the call flag, open the voice streams,
 * stream until the flag goes away (checked every 0.5s), close, repeat. QUIET between
 * calls — continuously poking the voice path between calls stops the NEXT call. */
static void *cap_thread(void *arg) {
    (void)arg;
    uint8_t pcm48[CAP_B48]; int16_t pcm16[FRAME_S];
    uint8_t adp[200], frame[PF_HDR + 200 + PF_TRAIL];
    adpcm_enc enc = {0};
    while (g_running) {
        if (!call_active()) { usleep(100000); continue; }
        pthread_mutex_lock(&g_amx); streams_up(); pthread_mutex_unlock(&g_amx);
        if (!g_cap) { sleep(1); continue; }   /* call up but graph not ready: retry 1/s */
        fprintf(stderr, "[audio] call flag up: voice streams open\n");
        int fails = 0; uint32_t k = 0;
        while (g_running) {
            if ((++k % 25) == 0 && !call_active()) { fprintf(stderr, "[audio] call flag down: closing\n"); break; }
            if (g_ipc > IPC_RECYCLE) { fprintf(stderr, "[audio] recycling worker mid-call (PAL fd leak, ipc=%d)\n", g_ipc); g_recycle = 1; break; }
            int n = pal_read_full(g_cap, pcm48, CAP_B48);
            if (n != CAP_B48) {                        /* call ended (EINVAL) or hiccup */
                if (++fails >= 25) { fprintf(stderr, "[audio] capture gone (rc=%d)\n", n); break; }
                usleep(20000); continue;
            }
            fails = 0;
            if (!g_cap_live) {                         /* first good frame => call is up */
                flip4_mute_save();                     /* remember handset routing, then */
                flip4_mute();                          /* silence it; S26 carries the call */
                g_cap_live = 1;
                pthread_create(&g_muteth, NULL, mute_thread, NULL);
                fprintf(stderr, "[audio] call up: downlink live (uplink %s)\n",
                        g_uplink ? (g_play ? "on" : "FAIL") : "off");
            }
            down48to16((int16_t *)pcm48, pcm16, FRAME_S);
            /* ponytail: diag — is the Flip4 capturing real far-end voice or silence? peak/sec. */
            { static uint32_t drx = 0; static int dpk = 0;   /* max over the whole second */
                for (int i = 0; i < FRAME_S; i++) { int a = pcm16[i]; if (a < 0) a = -a; if (a > dpk) dpk = a; }
                if ((++drx % 50) == 0) { fprintf(stderr, "[audio] downlink TX: frames=%u peak=%d tone=%d\n", drx, dpk, tone_on()); dpk = 0; } }
            int al = adpcm_encode(&enc, (uint8_t *)pcm16, FRAME_B, adp);
            int fl = pf_build(PT_AUDIO_ADPCM, g_seq++, adp, al, frame);
            pthread_mutex_lock(&g_wmx);
            if (g_client >= 0) {
                int o = 0; while (o < fl) { int w = send(g_client, frame + o, fl - o, MSG_NOSIGNAL);
                    if (w <= 0) break; o += w; }
            }
            pthread_mutex_unlock(&g_wmx);
            if (tone_on()) tone_frame();               /* diag uplink tone, paced by capture */
        }
        pthread_mutex_lock(&g_amx); streams_down(); pthread_mutex_unlock(&g_amx);
        /* Die after every call (or recycle) so the PAL server frees the fds it leaked for us. */
        if (g_recycle || !call_active()) { fflush(stderr); _exit(EXIT_RECYCLE); }
        if (g_running && call_active()) sleep(1);   /* read-fail mid-call: reopen at most 1/s */
    }
    return NULL;
}

static void audio_start(void) {
    if (g_running) return;
    if (!p_open) { fprintf(stderr, "[audio] PAL not loaded; cannot start\n"); return; }
    g_running = 1;                /* cap_thread touches PAL only while the call flag is up */
    pthread_create(&g_capth, NULL, cap_thread, NULL);
}

static void audio_stop(void) {
    if (!g_running) return;
    g_running = 0;
    pthread_join(g_capth, NULL);  /* cap_thread runs streams_down() on its way out */
    fprintf(stderr, "[audio] stopped\n");
}

/* uplink write @48k to PAL MUSIC. S26 mute (agent CALL_MUTE) and the diag kill-switch
 * flip4-noup both just skip the inject. */
static void write48(int16_t *pcm48, int n48) {
    pthread_mutex_lock(&g_amx);                 /* g_play may be closed by cap_thread */
    if (g_play && g_cap_live && n48 > 0 &&
        access("/data/local/tmp/flip4-call.muted", F_OK) != 0 &&
        access("/data/local/tmp/flip4-noup", F_OK) != 0) {
        struct pal_buffer b; memset(&b, 0, sizeof b);
        b.buffer = (uint8_t *)pcm48; b.size = (size_t)n48 * 2;
        p_write(g_play, &b); g_ipc++;
    }
    pthread_mutex_unlock(&g_amx);
}
/* ponytail: diag — touch /data/local/tmp/flip4-tone: cap_thread injects a 1 kHz tone every
 * 20 ms INSTEAD of the S26 mic, independent of whether the S26 sends frames at all. Proves
 * Flip4 -> modem -> far end on its own. */
static int tone_on(void) { return access("/data/local/tmp/flip4-tone", F_OK) == 0; }
static void tone_frame(void) {
    static uint32_t ph = 0;       /* 48 samples per 1 kHz cycle @ 48 kHz; triangle, ~-6 dBFS */
    int16_t pcm48[CAP_S48];
    for (int i = 0; i < CAP_S48; i++, ph++) { int t = (int)(ph % 48); pcm48[i] = (int16_t)((t < 24 ? t : 48 - t) * 1365 - 16384); }
    write48(pcm48, CAP_S48);
}
/* uplink: S26+ ADPCM -> decode -> upsample -> PAL MUSIC */
static void play16(const int16_t *pcm16, int ns) {
    if (ns <= 0 || tone_on()) return;
    int16_t pcm48[CAP_S48];                     /* ns<=FRAME_S, so ns*3<=CAP_S48 */
    if (ns > FRAME_S) ns = FRAME_S;
    up16to48(pcm16, ns, pcm48);
    write48(pcm48, ns * 3);
}

static void on_frame(void *ud, uint8_t type, uint32_t seq, const uint8_t *pl, int plen) {
    (void)ud; (void)seq;
    switch (type) {
        case PT_AUDIO_CONFIG: audio_start(); break;
        case PT_AUDIO_STOP:   audio_stop();  break;
        case PT_AUDIO_ADPCM: {
            if (!g_running) audio_start();           /* lazy auto-start */
            /* ponytail: diag — is the S26 actually sending mic frames? log once/sec. */
            static uint32_t urx = 0;
            int16_t pcm16[FRAME_S];
            int ns = adpcm_decode(pl, plen, (uint8_t *)pcm16, FRAME_S);
            static int upk = 0;                          /* max over the whole second */
            for (int i = 0; i < ns; i++) { int a = pcm16[i]; if (a < 0) a = -a; if (a > upk) upk = a; }
            if ((++urx % 50) == 0) {
                fprintf(stderr, "[audio] uplink RX: frames=%u plen=%d peak=%d play=%s live=%d muted=%d noup=%d\n",
                        urx, plen, upk, g_play ? "on" : "null", g_cap_live,
                        access("/data/local/tmp/flip4-call.muted", F_OK) == 0,
                        access("/data/local/tmp/flip4-noup", F_OK) == 0);
                upk = 0;
            }
            play16(pcm16, ns);
            break;
        }
        case PT_AUDIO_PCM: {
            if (!g_running) audio_start();
            play16((const int16_t *)pl, plen / 2);
            break;
        }
    }
}

/* Worker: owns ALL PAL work for one splice. libpalclient calls abort() (LOG(FATAL))
 * when an audio-HAL HIDL transaction fails — pal_stream_write at call-end or during a
 * HAL subsystem-restart returns FAILED_TRANSACTION and kills the process. There is no
 * client-side way to pre-check or catch that abort, so we quarantine it in a child:
 * the parent (socket owner) survives and re-forks us. Never returns. */
static void run_connection(int c) {
    int rc = p_init();
    if (rc) { fprintf(stderr, "[audio] pal_init rc=%d\n", rc); _exit(2); }
    fprintf(stderr, "[audio] splice connected\n");
    pthread_mutex_lock(&g_wmx); g_client = c; pthread_mutex_unlock(&g_wmx);
    /* Safe at splice-connect: cap_thread only stats CALL_FLAG until the Flip4 itself
     * reports a connected call, so nothing squats the voice path while idle. */
    audio_start();
    static pf_parser p; p.used = 0;   /* 256KB buf: keep off the stack */
    uint8_t buf[4096];
    for (;;) {
        int n = (int)recv(c, buf, sizeof buf, 0);
        if (n <= 0) break;
        pf_push(&p, buf, n, on_frame, NULL);
    }
    pthread_mutex_lock(&g_wmx); g_client = -1; pthread_mutex_unlock(&g_wmx);
    audio_stop();
    p_deinit();
    fprintf(stderr, "[audio] splice closed\n");
    _exit(0);        /* normal close -> parent stops re-forking this connection */
}

#ifndef AUDIO_SELFTEST
int main(int argc, char **argv) {
    if (argc > 1) g_capDev  = atoi(argv[1]);
    if (argc > 2) g_playDev = atoi(argv[2]);
    if (argc > 3) g_rate    = atoi(argv[3]);
    if (argc > 4) g_dir     = atoi(argv[4]);
    if (argc > 5) g_port    = atoi(argv[5]);
    if (argc > 6) g_uplink  = atoi(argv[6]);
    /* Parent only dlopens PAL (so fork()ed workers inherit the symbols); it NEVER
     * calls pal_init/read/write, so no PAL abort can ever reach it. */
    if (load_pal() < 0) { fprintf(stderr, "[audio] no PAL; cannot bridge audio\n"); return 1; }

    int ls = socket(AF_INET, SOCK_STREAM, 0);
    int one = 1; setsockopt(ls, SOL_SOCKET, SO_REUSEADDR, &one, sizeof one);
    struct sockaddr_in a; memset(&a, 0, sizeof a);
    a.sin_family = AF_INET; a.sin_port = htons(g_port);
    a.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    if (bind(ls, (struct sockaddr *)&a, sizeof a) < 0) { perror("bind"); return 1; }
    if (listen(ls, 1) < 0) { perror("listen"); return 1; }
    fprintf(stderr, "[audio] listening 127.0.0.1:%d  cap=dev%d dir%d play=dev%d rate=%d\n",
            g_port, g_capDev, g_dir, g_playDev, g_rate);

    for (;;) {
        int c = accept(ls, NULL, NULL);
        if (c < 0) { if (errno == EINTR) continue; break; }
        /* Run this splice in a worker; respawn it (same socket, so btbridge stays
         * connected and downlink resumes — no bridge bounce) until it exits cleanly. */
        for (;;) {
            time_t t0 = time(NULL);
            pid_t pid = fork();
            if (pid == 0) run_connection(c);          /* child: never returns */
            if (pid < 0) { perror("fork"); break; }
            int st = 0; while (waitpid(pid, &st, 0) < 0 && errno == EINTR) {}
            if (WIFEXITED(st) && WEXITSTATUS(st) == EXIT_RECYCLE) continue;   /* per-call/leak recycle */
            if (WIFEXITED(st)) break;                 /* clean close: done with splice */
            fprintf(stderr, "[audio] worker killed (sig %d); respawning\n",
                    WIFSIGNALED(st) ? WTERMSIG(st) : -1);
            flip4_unmute_force();                     /* crash skipped unmute -> un-stick handset */
            if (time(NULL) - t0 < 1) sleep(1);        /* ponytail: cap a crash-storm at 1/s */
        }
        close(c);
    }
    return 0;
}
#else
/* Self-check: the 3:1 resample is the only new non-trivial logic.
 * Build: cc -DAUDIO_SELFTEST -o rs flip4-audio.c pframe.c adpcm.c && ./rs  (host) */
#include <assert.h>
int main(void) {
    int16_t in[CAP_S48], mid[FRAME_S], up[CAP_S48];
    for (int i = 0; i < CAP_S48; i++) in[i] = (int16_t)(1000 + i);  /* smooth ramp */
    down48to16(in, mid, FRAME_S);
    /* box-average of a ramp = centre sample, within rounding */
    for (int i = 0; i < FRAME_S; i++) assert(mid[i] == in[3*i] + 1);
    up16to48(mid, FRAME_S, up);
    /* upsampled length is 3x, endpoints preserved, interior monotonic for a ramp */
    for (int i = 0; i < FRAME_S; i++) assert(up[3*i] == mid[i]);
    for (int i = 1; i < CAP_S48; i++) assert(up[i] >= up[i-1]);   /* non-decreasing */
    /* a constant signal must pass through both stages unchanged */
    for (int i = 0; i < CAP_S48; i++) in[i] = -4242;
    down48to16(in, mid, FRAME_S); assert(mid[0] == -4242 && mid[FRAME_S-1] == -4242);
    up16to48(mid, FRAME_S, up);   assert(up[0] == -4242 && up[CAP_S48-1] == -4242);
    printf("resample self-check OK\n");
    return 0;
}
#endif
