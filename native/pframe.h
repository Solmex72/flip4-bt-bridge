/*
 * pframe.h — PacketFrame wire codec in C, matching shared/.../PacketFrame.java.
 *   [0xF4][0x4B][ver=1][type:u8][seq:u32 BE][len:u32 BE][payload][crc32:u32 BE]
 *   crc32 = zlib CRC32 over header(12) + payload. Resync on magic.
 * Header-only; static functions. Used by flip4-data and flip4-audio.
 */
#ifndef PFRAME_H
#define PFRAME_H
#include <stdint.h>
#include <string.h>

#define PF_MAGIC0 0xF4
#define PF_MAGIC1 0x4B
#define PF_VER    0x01
#define PF_HDR    12
#define PF_TRAIL  4
#define PF_MAXPL  (256*1024)        /* our channels never exceed this */

/* PacketType codes we touch (see shared/.../PacketType.java). */
#define PT_TUN_IP_PACKET   0x60
#define PT_TUN_KEEPALIVE   0x61
#define PT_WIFI_REQUEST    0x70   /* S26->Flip4 control: request Wi-Fi fast path (sta_mac advisory) */
#define PT_WIFI_PROVISION  0x71   /* Flip4->S26 control: {ssid,psk,gw,prefix,relayPort} */
#define PT_WIFI_TEARDOWN   0x72   /* Flip4->S26 control: AP down, fall back to BT TUN */
#define PT_AUDIO_CONFIG    0x50
#define PT_AUDIO_ADPCM     0x51
#define PT_AUDIO_PCM       0x52
#define PT_AUDIO_STOP      0x53

static const uint32_t PF_CRCTAB[16] = {  /* nibble-table CRC32, poly 0xEDB88320 */
    0x00000000,0x1DB71064,0x3B6E20C8,0x26D930AC,0x76DC4190,0x6B6B51F4,
    0x4DB26158,0x5005713C,0xEDB88320,0xF00F9344,0xD6D6A3E8,0xCB61B38C,
    0x9B64C2B0,0x86D3D2D4,0xA00AE278,0xBDBDF21C };
static uint32_t pf_crc32(const uint8_t *b, int n) {
    uint32_t c = 0xFFFFFFFFu;
    for (int i = 0; i < n; i++) {
        c ^= b[i];
        c = (c >> 4) ^ PF_CRCTAB[c & 0xF];
        c = (c >> 4) ^ PF_CRCTAB[c & 0xF];
    }
    return c ^ 0xFFFFFFFFu;
}

/* Build a full frame into out (must hold PF_HDR+plen+PF_TRAIL). Returns total bytes. */
static int pf_build(uint8_t type, uint32_t seq, const uint8_t *pl, int plen, uint8_t *out) {
    out[0] = PF_MAGIC0; out[1] = PF_MAGIC1; out[2] = PF_VER; out[3] = type;
    out[4] = seq>>24; out[5] = seq>>16; out[6] = seq>>8; out[7] = seq;
    out[8] = plen>>24; out[9] = plen>>16; out[10] = plen>>8; out[11] = plen;
    if (plen > 0) memcpy(out + PF_HDR, pl, plen);
    uint32_t crc = pf_crc32(out, PF_HDR + plen);
    uint8_t *t = out + PF_HDR + plen;
    t[0] = crc>>24; t[1] = crc>>16; t[2] = crc>>8; t[3] = crc;
    return PF_HDR + plen + PF_TRAIL;
}

/* Streaming deframer: accumulate bytes, invoke cb per verified frame. */
typedef void (*pf_cb)(void *ud, uint8_t type, uint32_t seq, const uint8_t *pl, int plen);
typedef struct {
    uint8_t buf[PF_HDR + PF_MAXPL + PF_TRAIL];
    int used;
} pf_parser;

static void pf_push(pf_parser *p, const uint8_t *data, int n, pf_cb cb, void *ud) {
    /* append (drop oldest on overflow — should not happen within PF_MAXPL) */
    if (p->used + n > (int)sizeof(p->buf)) p->used = 0;
    memcpy(p->buf + p->used, data, n); p->used += n;
    int off = 0;
    for (;;) {
        /* find magic */
        while (off + 1 < p->used && !(p->buf[off] == PF_MAGIC0 && p->buf[off+1] == PF_MAGIC1)) off++;
        if (off + PF_HDR > p->used) break;                 /* need full header */
        const uint8_t *h = p->buf + off;
        if (h[2] != PF_VER) { off++; continue; }           /* bad version: resync */
        uint32_t seq = (h[4]<<24)|(h[5]<<16)|(h[6]<<8)|h[7];
        int len = (h[8]<<24)|(h[9]<<16)|(h[10]<<8)|h[11];
        if (len < 0 || len > PF_MAXPL) { off++; continue; } /* bad len: resync */
        int total = PF_HDR + len + PF_TRAIL;
        if (off + total > p->used) break;                  /* need full frame */
        uint32_t want = pf_crc32(h, PF_HDR + len);
        const uint8_t *tr = h + PF_HDR + len;
        uint32_t got = ((uint32_t)tr[0]<<24)|((uint32_t)tr[1]<<16)|((uint32_t)tr[2]<<8)|tr[3];
        if (want != got) { off++; continue; }              /* corrupt: resync */
        cb(ud, h[3], seq, h + PF_HDR, len);
        off += total;
    }
    /* compact */
    if (off > 0) { memmove(p->buf, p->buf + off, p->used - off); p->used -= off; }
}
#endif
