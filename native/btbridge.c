/*
 * btbridge — native Bluetooth bridge client for the Flip 4 (KaiOS).
 *
 * Runs with Bluetooth OFF in settings (b2g has released the stack). We stand
 * in for b2g: listen on the bluetoothd IPC socket, let the daemon connect its
 * command + notification channels, then speak the bluedroid daemon PDU protocol
 * to bring the adapter up and (later) open our three RFCOMM channels to the S26+.
 *
 * Protocol (from kaiostech/gecko-b2g dom/bluetooth/bluedroid):
 *   PDU = [service:u8][opcode:u8][len:u16 LE][payload...]   (one per SEQPACKET msg)
 *   opcode & 0x80  => a notification (arrives on the ntf channel)
 *   Services: SETUP=0x00  CORE/adapter=0x01  SOCKET=0x02
 *   SETUP.REGISTER_MODULE=0x01  payload [id:u8][mode:u8][maxClients:u32 LE]
 *   CORE.ENABLE=0x01 / DISABLE=0x02 (empty)   CORE.ADAPTER_STATE_CHANGED ntf=0x81 [on:u8]
 *   SOCKET.LISTEN=0x01 / CONNECT=0x02 ; RFCOMM type=0x01 ; flags encrypt=1 auth=2
 *
 * This build does an enable->confirm->disable cycle as a self-test.
 * Build: armv7a-linux-androideabi21-clang -O2 -o btbridge btbridge.c
 * Run:   btbridge [bluetoothd_socket1] 2>log   (then: setprop ctl.start bluetoothd_socket1)
 */
#define _GNU_SOURCE
#include <errno.h>
#include <poll.h>
#include <pthread.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <netinet/in.h>

#define SVC_SETUP   0x00
#define SVC_CORE    0x01
#define SVC_SOCKET  0x02
#define OP_REGISTER 0x01
#define OP_ENABLE   0x01
#define OP_DISABLE  0x02
#define OP_SET_PROP 0x05   /* CORE.SET_ADAPTER_PROPERTY */
#define PROP_SCAN_MODE 0x07
#define SCAN_CONNECTABLE 0x01
#define OP_LISTEN   0x01   /* on SVC_SOCKET */
#define NTF_ADAPTER_STATE 0x81

#define SOCK_RFCOMM 0x01   /* BluetoothSocketType::RFCOMM */
#define SOCK_FLAGS  0x03   /* encrypt|auth; matches createRfcommSocketToServiceRecord */
#define SVCNAME_LEN 256    /* BluetoothServiceName fixed buffer */

/* The three channel UUIDs (big-endian, matching BridgeConstants strings). */
static const unsigned char UUID_CONTROL[16] =
    {0xa1,0x0f,0x40,0x01,0x7c,0x3b,0x4c,0x9a,0x9e,0x21,0x8b,0x4f,0x00,0x00,0x00,0x01};
static const unsigned char UUID_AUDIO[16] =
    {0xa1,0x0f,0x40,0x01,0x7c,0x3b,0x4c,0x9a,0x9e,0x21,0x8b,0x4f,0x00,0x00,0x00,0x02};
static const unsigned char UUID_DATA[16] =
    {0xa1,0x0f,0x40,0x01,0x7c,0x3b,0x4c,0x9a,0x9e,0x21,0x8b,0x4f,0x00,0x00,0x00,0x03};

#define MAXFDS 8
#define BUFSZ  4096

/* BLE secondary link (iPhone): GATT module, from gecko-b2g BluetoothDaemonGattInterface. */
#define SVC_GATT          0x09
#define G_SRV_REGISTER    0x21
#define G_SRV_ADD_SERVICE 0x25
#define G_SRV_SEND_IND    0x28
#define G_SRV_SEND_RSP    0x29
#define G_ADV_REGISTER    0x61
#define G_ADV_START       0x67
#define GN_SRV_REGISTERED 0xa1   /* [status:i32][serverIf:i32][uuid:16] */
#define GN_SRV_CONNECTION 0xa2   /* [connId:i32][serverIf:i32][connected:i32][addr:6] */
#define GN_SRV_SVC_ADDED  0xa3   /* [status:i32][serverIf:i32][count:i32][31-byte elements] */
#define GN_REQ_READ_CHAR  0xa6
#define GN_REQ_READ_DESC  0xa7
#define GN_REQ_WRITE_CHAR 0xa8
#define GN_REQ_WRITE_DESC 0xa9
#define GN_IND_SENT       0xac   /* [conn:i32][status:i32], one per notification */
#define GN_CONGESTION     0xad   /* [conn:i32][congested:u8] */
#define GN_MTU_CHANGED    0xae   /* not parsed by gecko; assumed [connId:i32][mtu:i32] */
#define GN_ADV_REGISTERED 0xe1   /* [status:i32][advId:u8][uuid:16] */
#define GN_ADV_STARTED    0xe7   /* [status:i32][advId:u8] */
#define OP_SSP_REPLY      0x11   /* CORE: [addr:6][variant:u8][accept:u8][passkey:u32] */
#define NTF_SSP_REQUEST   0x87
#define NTF_BOND_STATE    0x88
#define NOBLE_FLAG    "/data/local/tmp/flip4-noble"     /* exists -> no BLE at all */
#define PAIR_FLAG     "/data/local/tmp/flip4-ble-pair"  /* touch it to open a pairing window */
#define PAIR_WINDOW_S 120
#define BLE_AUDIO_FLAG "/data/local/tmp/flip4-audio.ble"  /* agent: exists = iPhone answered/dialed last */

static int g_q[2] = { -1, -1 };  /* ntf thread -> main loop: GATT + pairing notifications */

/* Per-packet BLE traffic (audio notifications, phone writes) would flood the log. */
static int noisy(int svc, int op) {
    return svc == SVC_GATT && (op == G_SRV_SEND_IND || op == GN_REQ_WRITE_CHAR || op == GN_IND_SENT);
}

static pthread_mutex_t logmx = PTHREAD_MUTEX_INITIALIZER;
static volatile int g_adapter = -1;   /* -1 unknown, 0 off, 1 on */
static int g_cmd = -1, g_ntf = -1;

static void logp(const char *tag, int svc, int op, const unsigned char *p, int n, int nfds) {
    struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t);
    pthread_mutex_lock(&logmx);
    fprintf(stderr, "%ld.%03ld %-5s svc=0x%02x op=0x%02x len=%d fds=%d:",
            (long)t.tv_sec, t.tv_nsec/1000000L, tag, svc, op, n, nfds);
    int lim = n < 64 ? n : 64;
    for (int i = 0; i < lim; i++) fprintf(stderr, " %02x", p[i]);
    fputc('\n', stderr);
    pthread_mutex_unlock(&logmx);
    fflush(stderr);
}

static socklen_t abstract_addr(struct sockaddr_un *a, const char *name) {
    memset(a, 0, sizeof(*a));
    a->sun_family = AF_UNIX;
    a->sun_path[0] = '\0';
    size_t n = strlen(name);
    memcpy(a->sun_path + 1, name, n);
    return (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + n + 1); /* trailing NUL */
}

/* Send one command PDU on the command channel. */
static int send_pdu(int svc, int op, const unsigned char *payload, int plen) {
    unsigned char buf[BUFSZ];
    buf[0] = (unsigned char)svc;
    buf[1] = (unsigned char)op;
    buf[2] = (unsigned char)(plen & 0xff);
    buf[3] = (unsigned char)((plen >> 8) & 0xff);
    if (plen > 0) memcpy(buf + 4, payload, plen);
    if (!noisy(svc, op)) logp("TX", svc, op, buf + 4, plen, 0);
    return (int)send(g_cmd, buf, 4 + plen, MSG_NOSIGNAL);
}

/* Read one PDU from fd into out; returns payload length or -1.
 * If fdsout != NULL, the received SCM_RIGHTS fds are copied there (up to MAXFDS). */
static int read_pdu(int fd, int *svc, int *op, unsigned char *payload, int *nfds, int *fdsout) {
    unsigned char buf[BUFSZ];
    char cbuf[CMSG_SPACE(sizeof(int) * MAXFDS)];
    struct iovec iov = { buf, sizeof(buf) };
    struct msghdr m = { 0 };
    m.msg_iov = &iov; m.msg_iovlen = 1;
    m.msg_control = cbuf; m.msg_controllen = sizeof(cbuf);
    ssize_t n = recvmsg(fd, &m, 0);
    if (n < 4) return -1;
    *svc = buf[0]; *op = buf[1];
    int plen = buf[2] | (buf[3] << 8);
    if (plen > BUFSZ - 4) plen = BUFSZ - 4;
    memcpy(payload, buf + 4, plen);
    int f = 0;
    for (struct cmsghdr *c = CMSG_FIRSTHDR(&m); c; c = CMSG_NXTHDR(&m, c))
        if (c->cmsg_level == SOL_SOCKET && c->cmsg_type == SCM_RIGHTS) {
            f = (int)((c->cmsg_len - CMSG_LEN(0)) / sizeof(int));
            if (fdsout) memcpy(fdsout, CMSG_DATA(c), f * sizeof(int));
        }
    *nfds = f;
    return plen;
}

/* Read a raw framed message off a transferred socket fd (not a PDU): used for the
 * listen fd's sock_connect_signal_t and for the client data channels. Returns bytes
 * read, fills fdsout/nfds with any transferred fd. */
static int read_raw(int fd, unsigned char *buf, int cap, int *nfds, int *fdsout) {
    char cbuf[CMSG_SPACE(sizeof(int) * MAXFDS)];
    struct iovec iov = { buf, cap };
    struct msghdr m = { 0 };
    m.msg_iov = &iov; m.msg_iovlen = 1;
    m.msg_control = cbuf; m.msg_controllen = sizeof(cbuf);
    ssize_t n = recvmsg(fd, &m, 0);
    if (n <= 0) { *nfds = 0; return (int)n; }
    int f = 0;
    for (struct cmsghdr *c = CMSG_FIRSTHDR(&m); c; c = CMSG_NXTHDR(&m, c))
        if (c->cmsg_level == SOL_SOCKET && c->cmsg_type == SCM_RIGHTS) {
            f = (int)((c->cmsg_len - CMSG_LEN(0)) / sizeof(int));
            if (fdsout) memcpy(fdsout, CMSG_DATA(c), f * sizeof(int));
        }
    *nfds = f;
    return (int)n;
}

/* Notification-channel reader: tracks adapter state, logs everything. */
static void *ntf_thread(void *arg) {
    (void)arg;
    unsigned char p[BUFSZ];
    for (;;) {
        int svc, op, nf;
        int n = read_pdu(g_ntf, &svc, &op, p, &nf, NULL);
        if (n < 0) { logp("NTF!", 0, 0, p, 0, 0); break; }
        if (!noisy(svc, op)) logp("NTF", svc, op, p, n, nf);
        if (svc == SVC_CORE && op == NTF_ADAPTER_STATE && n >= 1)
            g_adapter = p[0] ? 1 : 0;
        /* Everything that needs a reply goes to the main loop, which owns the cmd channel. */
        if (svc == SVC_GATT || (svc == SVC_CORE && (op == NTF_SSP_REQUEST || op == NTF_BOND_STATE))) {
            unsigned char h[4] = { (unsigned char)svc, (unsigned char)op,
                                   (unsigned char)(n & 0xff), (unsigned char)(n >> 8) };
            struct iovec iv[2] = { { h, 4 }, { p, (size_t)n } };
            struct msghdr m = { 0 }; m.msg_iov = iv; m.msg_iovlen = 2;
            sendmsg(g_q[1], &m, MSG_NOSIGNAL);
        }
    }
    return NULL;
}

/* Send a command and read its response off the command channel.
 * If fdout != NULL, stores the first SCM_RIGHTS fd from the response (-1 if none). */
static int cmd_ex(int svc, int op, const unsigned char *payload, int plen, int *fdout) {
    if (send_pdu(svc, op, payload, plen) < 0) { perror("send"); return -1; }
    unsigned char p[BUFSZ];
    int rsvc, rop, nf, fds[MAXFDS];
    int n = read_pdu(g_cmd, &rsvc, &rop, p, &nf, fds);
    if (n < 0) { logp("RX!", 0, 0, p, 0, 0); return -1; }
    if (!noisy(svc, op) || rop == 0x00) logp("RX", rsvc, rop, p, n, nf);
    if (fdout) *fdout = (nf > 0) ? fds[0] : -1;
    /* opcode 0x00 on a service = ERROR response */
    if (rop == 0x00 && svc != SVC_SETUP) return -2;
    return n;
}
static int cmd(int svc, int op, const unsigned char *payload, int plen) {
    return cmd_ex(svc, op, payload, plen, NULL);
}

/* Open one RFCOMM server channel: SOCKET.LISTEN with the UUID (auto channel, secure).
 * Returns the listen fd the daemon transfers back, or -1. */
static int open_channel(const char *label, const unsigned char uuid[16]) {
    unsigned char pl[1 + SVCNAME_LEN + 16 + 4 + 1];
    int o = 0;
    pl[o++] = SOCK_RFCOMM;
    memset(pl + o, 0, SVCNAME_LEN);
    strncpy((char *)(pl + o), label, SVCNAME_LEN - 1);
    o += SVCNAME_LEN;
    memcpy(pl + o, uuid, 16); o += 16;
    pl[o++] = 0xff; pl[o++] = 0xff; pl[o++] = 0xff; pl[o++] = 0xff;  /* channel = -1 LE */
    pl[o++] = SOCK_FLAGS;
    int fd = -1;
    int r = cmd_ex(SVC_SOCKET, OP_LISTEN, pl, o, &fd);
    if (r < 0 || fd < 0) { fprintf(stderr, "LISTEN %s FAILED (r=%d fd=%d)\n", label, r, fd); return -1; }
    fprintf(stderr, "LISTEN %s -> listen fd=%d\n", label, fd); fflush(stderr);
    return fd;
}

/* The on-device chrome agent (flip4-agent.js) listens here; btbridge splices the
 * RFCOMM Control channel to it, and the agent speaks PacketFrame + navigator.b2g.*. */
#define AGENT_PORT 8111

struct client { int cfd; int peer; const char *label; int stripped; };

/* from_ble: connect from 127.0.0.2 so the agent can tell the iPhone's link from the S26's. */
static int connect_local(int port, int from_ble) {
    int s = socket(AF_INET, SOCK_STREAM, 0);
    if (s < 0) return -1;
    struct sockaddr_in a;
    if (from_ble) {
        memset(&a, 0, sizeof(a));
        a.sin_family = AF_INET;
        a.sin_addr.s_addr = htonl(0x7f000002);
        if (bind(s, (struct sockaddr *)&a, sizeof(a)) < 0) { close(s); return -1; }
    }
    memset(&a, 0, sizeof(a));
    a.sin_family = AF_INET;
    a.sin_port = htons(port);
    a.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    if (connect(s, (struct sockaddr *)&a, sizeof(a)) < 0) { close(s); return -1; }
    return s;
}
static int write_all(int fd, const unsigned char *b, int n) {
    int o = 0;
    while (o < n) { int w = (int)send(fd, b + o, n - o, MSG_NOSIGNAL); if (w <= 0) return -1; o += w; }
    return 0;
}
static void close_client(struct client *c) {
    if (c->cfd >= 0) { close(c->cfd); c->cfd = -1; }
    if (c->peer >= 0) { close(c->peer); c->peer = -1; }
}


/* ================= BLE GATT secondary link (iPhone) =================
 * Runs beside the RFCOMM channels, same backends: the control characteristic
 * splices to the agent (:8111), the audio characteristic to flip4-audio (:8112).
 * Phone writes -> backend bytes; backend bytes -> notifications (chunked to MTU-3).
 * The PacketFrame stream inside is unchanged, so the phone just reassembles bytes.
 * All attributes need an encrypted link, so the phone must pair, and pairing is only
 * accepted while PAIR_FLAG is fresh: anyone in radio range could otherwise send SMS. */
static const unsigned char UUID_BLE_APP[16]   = /* app id for the server + advertiser */
    {0xa1,0x0f,0x40,0x01,0x7c,0x3b,0x4c,0x9a,0x9e,0x21,0x8b,0x4f,0x00,0x00,0x00,0x20};
static const unsigned char UUID_BLE_SVC[16]   =
    {0xa1,0x0f,0x40,0x01,0x7c,0x3b,0x4c,0x9a,0x9e,0x21,0x8b,0x4f,0x00,0x00,0x00,0x10};
static const unsigned char UUID_BLE_CTRL[16]  =
    {0xa1,0x0f,0x40,0x01,0x7c,0x3b,0x4c,0x9a,0x9e,0x21,0x8b,0x4f,0x00,0x00,0x00,0x11};
static const unsigned char UUID_BLE_AUDIO[16] =
    {0xa1,0x0f,0x40,0x01,0x7c,0x3b,0x4c,0x9a,0x9e,0x21,0x8b,0x4f,0x00,0x00,0x00,0x12};
static const unsigned char UUID_CCCD[16]      =
    {0x00,0x00,0x29,0x02,0x00,0x00,0x10,0x00,0x80,0x00,0x00,0x80,0x5f,0x9b,0x34,0xfb};

#define PROP_WNR_W_NOTIFY 0x1c   /* WRITE_NO_RESPONSE | WRITE | NOTIFY */
#define PERM_W_ENC        0x20   /* GATT_ATTR_PERM_BIT_WRITE_ENCRYPTED */
#define PERM_RW_ENC       0x22   /* READ_ENCRYPTED | WRITE_ENCRYPTED */

/* ob: backend bytes waiting to go out as notifications (flow-controlled, see ble_flush) */
#define BLE_OB_CAP (256 * 1024)
struct blech { const char *label; int port; unsigned h, hc; int peer, notify; unsigned char *ob; int on, cap; };
static unsigned char g_ob_ctrl[BLE_OB_CAP], g_ob_audio[2048];   /* audio: ~10 frames, older is useless */
static struct blech g_ble[2] = {
    { "BleControl", AGENT_PORT, 0, 0, -1, 0, g_ob_ctrl,  0, sizeof g_ob_ctrl },
    { "BleAudio",   8112,       0, 0, -1, 0, g_ob_audio, 0, sizeof g_ob_audio },
};
static int g_srv_if = -1, g_adv_id = -1, g_conn_id = -1, g_mtu = 23;
/* One notification in flight; its bytes stay at the head of ob until the daemon says it went. */
static struct blech *g_fly; static int g_fly_len, g_congested; static struct timespec g_fly_t, g_cong_t;
/* Control bytes are paced. bluedroid throws away its own ATT replies while the link's queue is
 * congested; iOS asks something ~2.4 s after connecting, mid SMS sync, got no reply and hung up on
 * the 30 s ATT timeout. The link drains a 512 B notification in 13-42 ms (HCI trace 2026-12-23).
 * ponytail: the gap doubles on congestion and creeps back; raise CTRL_GAP_MS if 32 s drops return. */
#define CTRL_GAP_MS 40
static int g_gap = CTRL_GAP_MS; static struct timespec g_ctrl_t;
static long ms_since(const struct timespec *t) {
    struct timespec n; clock_gettime(CLOCK_MONOTONIC, &n);
    return (n.tv_sec - t->tv_sec) * 1000L + (n.tv_nsec - t->tv_nsec) / 1000000;
}
static void ble_flush(void); static void ble_sent(int status); static void ble_reset_out(void);

struct pk { unsigned char b[BUFSZ]; int n; };
static void p8(struct pk *k, unsigned v)  { if (k->n < BUFSZ) k->b[k->n++] = (unsigned char)v; }
static void p16(struct pk *k, unsigned v) { p8(k, v & 0xff); p8(k, (v >> 8) & 0xff); }
static void p32(struct pk *k, unsigned v) { p16(k, v & 0xffff); p16(k, (v >> 16) & 0xffff); }
static void pbytes(struct pk *k, const unsigned char *s, int n) { for (int i = 0; i < n; i++) p8(k, s[i]); }
/* The daemon takes GATT UUIDs big-endian (gecko's PackReversed undoes its own LE storage);
 * only the over-the-air advertising data is little-endian. Verified on device 2026-12-17. */
static void puuid(struct pk *k, const unsigned char be[16]) { pbytes(k, be, 16); }
static void puuid_le(struct pk *k, const unsigned char be[16]) { for (int i = 15; i >= 0; i--) p8(k, be[i]); }
static unsigned g16(const unsigned char *p) { return p[0] | (p[1] << 8); }
static int g32(const unsigned char *p) { return (int)(p[0] | (p[1] << 8) | (p[2] << 16) | ((unsigned)p[3] << 24)); }

static void db_el(struct pk *k, const unsigned char uuid[16], int type, unsigned props, unsigned perms) {
    p16(k, 0); puuid(k, uuid); p32(k, (unsigned)type);   /* id, uuid, type */
    p16(k, 0); p16(k, 0); p16(k, 0);                      /* handle/start/end: daemon assigns */
    p8(k, props); p16(k, perms);
}

static int pair_window_open(void) {
    struct stat st;
    return stat(PAIR_FLAG, &st) == 0 && time(NULL) - st.st_mtime <= PAIR_WINDOW_S;
}

static void ble_handle(int svc, int op, unsigned char *p, int n);

/* Pull one queued notification. Returns payload length, or -1 on timeout. */
static int q_pop(int *svc, int *op, unsigned char *p, int ms) {
    struct pollfd f = { g_q[0], POLLIN, 0 };
    if (poll(&f, 1, ms) <= 0) return -1;
    unsigned char b[BUFSZ];
    int n = (int)recv(g_q[0], b, sizeof b, 0);
    if (n < 4) return -1;
    *svc = b[0]; *op = b[1];
    memcpy(p, b + 4, n - 4);
    return n - 4;
}
/* Setup: wait for one notification; anything else that arrives goes to the normal handler. */
static int q_wait(int want_op, unsigned char *p, int ms) {
    for (int waited = 0; waited < ms; waited += 100) {
        int svc, op, n = q_pop(&svc, &op, p, 100);
        if (n < 0) continue;
        if (svc == SVC_GATT && op == want_op) return n;
        ble_handle(svc, op, p, n);
    }
    fprintf(stderr, "BLE: no ntf 0x%02x within %d ms\n", want_op, ms);
    return -1;
}

static int ble_advertise(void) {
    /* flags (LE general discoverable, no BR/EDR) + the complete 128-bit service UUID,
     * so CoreBluetooth can scanForPeripherals(withServices:) and wake on it */
    struct pk adv = { .n = 0 };
    p8(&adv, 2); p8(&adv, 0x01); p8(&adv, 0x06);
    p8(&adv, 17); p8(&adv, 0x07); puuid_le(&adv, UUID_BLE_SVC);
    struct pk k = { .n = 0 };
    p8(&k, (unsigned)g_adv_id);
    p16(&k, 0x0013);                  /* legacy ADV_IND: connectable + scannable */
    p32(&k, 400); p32(&k, 480);       /* 250-300 ms interval (units of 0.625 ms) */
    p8(&k, 0x07);                     /* channels 37/38/39 */
    p8(&k, (unsigned char)(signed char)-7);  /* tx power, gecko's default */
    p8(&k, 1); p8(&k, 1);             /* primary/secondary PHY: LE 1M */
    p8(&k, 0);                        /* no scan-request notifications */
    p16(&k, (unsigned)adv.n); p16(&k, 0);
    pbytes(&k, adv.b, adv.n);
    p32(&k, 0);                       /* timeout: none */
    unsigned char p[BUFSZ];
    if (cmd(SVC_GATT, G_ADV_START, k.b, k.n) < 0) { fprintf(stderr, "BLE: start advertising cmd FAILED\n"); return -1; }
    int n = q_wait(GN_ADV_STARTED, p, 3000);
    if (n < 4 || g32(p) != 0) { fprintf(stderr, "BLE: advertising did not start (status=%d)\n", n >= 4 ? g32(p) : -1); return -1; }
    fprintf(stderr, "*** BLE ADVERTISING ***\n"); fflush(stderr);
    return 0;
}

static int ble_setup(void) {
    if (access(NOBLE_FLAG, F_OK) == 0) { fprintf(stderr, "BLE: off (%s exists)\n", NOBLE_FLAG); return -1; }
    unsigned char reg[6] = { SVC_GATT, 0x00, 0x01, 0x00, 0x00, 0x00 };   /* mode 0, 1 client, as gecko */
    if (cmd(SVC_SETUP, OP_REGISTER, reg, 6) < 0) { fprintf(stderr, "BLE: register GATT module FAILED\n"); return -1; }

    unsigned char p[BUFSZ]; struct pk k; int n;
    k.n = 0; puuid(&k, UUID_BLE_APP);
    if (cmd(SVC_GATT, G_SRV_REGISTER, k.b, k.n) < 0 || (n = q_wait(GN_SRV_REGISTERED, p, 3000)) < 8 || g32(p) != 0) {
        fprintf(stderr, "BLE: register server FAILED\n"); return -1;
    }
    g_srv_if = g32(p + 4);

    /* one primary service; control + audio characteristics, each with its CCCD */
    k.n = 0; p32(&k, (unsigned)g_srv_if); p32(&k, 5);
    db_el(&k, UUID_BLE_SVC,   0, 0, 0);
    db_el(&k, UUID_BLE_CTRL,  3, PROP_WNR_W_NOTIFY, PERM_W_ENC);
    db_el(&k, UUID_CCCD,      4, 0, PERM_RW_ENC);
    db_el(&k, UUID_BLE_AUDIO, 3, PROP_WNR_W_NOTIFY, PERM_W_ENC);
    db_el(&k, UUID_CCCD,      4, 0, PERM_RW_ENC);
    if (cmd(SVC_GATT, G_SRV_ADD_SERVICE, k.b, k.n) < 0 || (n = q_wait(GN_SRV_SVC_ADDED, p, 3000)) < 12 || g32(p) != 0) {
        fprintf(stderr, "BLE: add service FAILED\n"); return -1;
    }
    if (g32(p + 8) != 5 || n < 12 + 5 * 31) { fprintf(stderr, "BLE: add service returned %d elements\n", g32(p + 8)); return -1; }
    unsigned h[5];
    for (int i = 0; i < 5; i++) h[i] = g16(p + 12 + i * 31 + 22);   /* id2 uuid16 type4 -> handle */
    g_ble[0].h = h[1]; g_ble[0].hc = h[2];
    g_ble[1].h = h[3]; g_ble[1].hc = h[4];
    fprintf(stderr, "BLE: server_if=%d service=0x%x ctrl=0x%x/0x%x audio=0x%x/0x%x\n",
            g_srv_if, h[0], h[1], h[2], h[3], h[4]);

    k.n = 0; puuid(&k, UUID_BLE_APP);
    if (cmd(SVC_GATT, G_ADV_REGISTER, k.b, k.n) < 0 || (n = q_wait(GN_ADV_REGISTERED, p, 3000)) < 5 || g32(p) != 0) {
        fprintf(stderr, "BLE: register advertiser FAILED\n"); return -1;
    }
    g_adv_id = p[4];
    return ble_advertise();
}

static void ble_peer_open(struct blech *c) {
    if (c->peer >= 0) return;
    c->peer = connect_local(c->port, 1);
    fprintf(stderr, "%s splice -> 127.0.0.1:%d peer=%d%s\n", c->label, c->port, c->peer,
            c->peer < 0 ? " (handler not up!)" : "");
    fflush(stderr);
}
static void ble_peer_close(struct blech *c) {
    if (c->peer >= 0) { close(c->peer); c->peer = -1; }
}

static void ble_send_rsp(int conn, int trans, unsigned handle, int offset, int status,
                         const unsigned char *v, int len) {
    struct pk k = { .n = 0 };
    p32(&k, (unsigned)conn); p32(&k, (unsigned)trans);
    p16(&k, handle); p16(&k, (unsigned)offset); p8(&k, 0);   /* auth req: none */
    p32(&k, (unsigned)status); p16(&k, (unsigned)len); pbytes(&k, v, len);
    cmd(SVC_GATT, G_SRV_SEND_RSP, k.b, k.n);
}

static struct blech *ble_by_handle(unsigned h, int *is_cccd) {
    for (int i = 0; i < 2; i++) {
        if (g_ble[i].h == h)  { *is_cccd = 0; return &g_ble[i]; }
        if (g_ble[i].hc == h) { *is_cccd = 1; return &g_ble[i]; }
    }
    return NULL;
}

/* GATT server request from the daemon (bt-gatt-io.c, not gecko: handle/offset are i32 here).
 * write: [conn:i32][trans:i32][addr:6][handle:i32][offset:i32][len:i32][needRsp:u8][isPrep:u8][value]
 * read:  [conn:i32][trans:i32][addr:6][handle:i32][offset:i32][isLong:u8] */
struct gatt_req { int conn, trans, off, len, need_rsp; unsigned h; unsigned char *v; };
static int ble_parse_req(int write, unsigned char *p, int n, struct gatt_req *r) {
    if (n < (write ? 28 : 22)) return -1;
    r->conn = g32(p); r->trans = g32(p + 4); r->h = (unsigned)g32(p + 14); r->off = g32(p + 18);
    r->len = 0; r->need_rsp = 1; r->v = p + 28;
    if (write) {
        r->len = g32(p + 22); r->need_rsp = p[26];
        if (r->len < 0 || 28 + r->len > n) return -1;
    }
    return 0;
}

static void ble_handle(int svc, int op, unsigned char *p, int n) {
    if (svc == SVC_CORE && op == NTF_SSP_REQUEST && n >= 15) {
        /* [addr:6][name][cod:u32][variant:u8][passkey:u32]: the name's width varies, read the tail */
        unsigned passkey = (unsigned)g32(p + n - 4);
        int variant = p[n - 5];
        int ok = pair_window_open() && variant != 1;   /* 1 = passkey entry: we have no keypad */
        fprintf(stderr, "*** PAIR REQUEST %02x:%02x:%02x:%02x:%02x:%02x variant=%d code=%06u -> %s ***\n",
                p[0], p[1], p[2], p[3], p[4], p[5], variant, passkey,
                ok ? "ACCEPT" : "REJECT (touch " PAIR_FLAG " to open a window)");
        fflush(stderr);
        struct pk k = { .n = 0 };
        pbytes(&k, p, 6); p8(&k, (unsigned)variant); p8(&k, (unsigned)ok); p32(&k, passkey);
        cmd(SVC_CORE, OP_SSP_REPLY, k.b, k.n);
        return;
    }
    if (svc != SVC_GATT) return;   /* bond state etc.: already logged by the ntf thread */

    if (op == GN_SRV_CONNECTION && n >= 18) {
        int conn = g32(p), up = g32(p + 8);
        unsigned char *a = p + 12;
        fprintf(stderr, "*** BLE %s %02x:%02x:%02x:%02x:%02x:%02x conn=%d ***\n",
                up ? "CONNECTED" : "DISCONNECTED", a[0], a[1], a[2], a[3], a[4], a[5], conn);
        fflush(stderr);
        if (up) { g_conn_id = conn; g_mtu = 23; ble_reset_out(); }   /* ponytail: one central at a time; the latest wins */
        else if (conn == g_conn_id) {
            g_conn_id = -1;
            for (int i = 0; i < 2; i++) { ble_peer_close(&g_ble[i]); g_ble[i].notify = 0; }
            ble_reset_out();
            ble_advertise();   /* a connection consumes legacy advertising */
        }
    } else if (op == GN_IND_SENT && n >= 8) {
        if (g32(p) == g_conn_id) ble_sent(g32(p + 4));
    } else if (op == GN_CONGESTION && n >= 5) {
        if (g32(p) == g_conn_id) { g_congested = p[4]; clock_gettime(CLOCK_MONOTONIC, &g_cong_t); if (!g_congested) ble_flush(); }
    } else if (op == GN_MTU_CHANGED && n >= 8) {
        int m = g32(p + 4);
        if (g32(p) == g_conn_id && m >= 23 && m <= 517) g_mtu = m;
        fprintf(stderr, "BLE: mtu -> %d\n", g_mtu); fflush(stderr);
    } else if (op == GN_REQ_WRITE_CHAR || op == GN_REQ_WRITE_DESC) {
        struct gatt_req r;
        if (ble_parse_req(1, p, n, &r) < 0) { fprintf(stderr, "BLE: bad write request (%d bytes)\n", n); fflush(stderr); return; }
        int conn = r.conn, trans = r.trans, off = r.off, len = r.len, need_rsp = r.need_rsp, is_cccd = 0, status = 0;
        unsigned h = r.h;
        unsigned char *v = r.v;
        struct blech *c = ble_by_handle(h, &is_cccd);
        if (!c) status = 0x01;   /* ATT invalid handle */
        else if (is_cccd) {
            c->notify = len >= 1 && (v[0] & 1);
            fprintf(stderr, "%s notify %s\n", c->label, c->notify ? "ON" : "OFF"); fflush(stderr);
            if (!c->notify) { ble_peer_close(c); if (g_fly == c) g_fly = NULL; c->on = 0; }
            else if (c != &g_ble[1]) ble_peer_open(c);   /* audio: the arbiter decides */
        } else {
            if (c != &g_ble[1]) ble_peer_open(c);
            if (c->peer >= 0 && write_all(c->peer, v, len) < 0) ble_peer_close(c);
        }
        if (need_rsp) ble_send_rsp(conn, trans, h, off, status, v, len);
    } else if (op == GN_REQ_READ_CHAR || op == GN_REQ_READ_DESC) {
        struct gatt_req r;
        int is_cccd = 0;
        if (ble_parse_req(0, p, n, &r) < 0) return;
        struct blech *c = ble_by_handle(r.h, &is_cccd);
        unsigned char v[2] = { (unsigned char)(c && is_cccd && c->notify), 0 };
        ble_send_rsp(r.conn, r.trans, r.h, r.off, c ? 0 : 0x01, v, c && is_cccd ? 2 : 0);
    }
}

/* Who sends next: audio at once (it is slow and steady), control only when its gap has passed. */
static struct blech *ble_next(void) {
    if (g_ble[1].on) return &g_ble[1];
    return g_ble[0].on && ms_since(&g_ctrl_t) >= g_gap ? &g_ble[0] : NULL;
}

/* Send the next chunk if nothing is in flight and the link isn't congested. Audio first.
 * Firing notifications blind overruns bluedroid's queue (status 0x81/0x8f, bytes lost). */
static void ble_flush(void) {
    if (g_fly || g_congested || g_conn_id < 0) return;
    struct blech *c = ble_next();
    if (!c) return;
    int chunk = g_mtu - 3 < 512 ? g_mtu - 3 : 512, m = c->on < chunk ? c->on : chunk;
    struct pk k = { .n = 0 };
    p32(&k, (unsigned)g_srv_if); p32(&k, c->h); p32(&k, (unsigned)g_conn_id);   /* handle is i32 here */
    p32(&k, (unsigned)m); p32(&k, 0);   /* confirm=0: notification, not indication */
    pbytes(&k, c->ob, m);
    if (cmd(SVC_GATT, G_SRV_SEND_IND, k.b, k.n) < 0) return;   /* retried next tick */
    g_fly = c; g_fly_len = m; clock_gettime(CLOCK_MONOTONIC, &g_fly_t);
    if (c == &g_ble[0]) g_ctrl_t = g_fly_t;
}

/* Daemon's verdict on the in-flight notification: drop its bytes on success, else resend.
 * 0x8f GATT_CONGESTED means bluedroid DID queue it and wants us to pause: resending it
 * duplicated bytes mid-frame and the iPhone dropped the whole SMS sync on the bad CRC. */
#define GATT_CONGESTED 0x8f
/* ponytail: diag for the iPhone audio bring-up - bytes flip4-audio gave us vs bytes the
 * daemon took, logged every 5 s while audio flows. Drop once iPhone call audio is proven. */
static long g_aud_in, g_aud_sent, g_aud_drop;
static void ble_audio_stats(void) {
    static time_t last;
    time_t now = time(NULL);
    if (now - last < 5 || !(g_aud_in | g_aud_sent | g_aud_drop)) return;
    fprintf(stderr, "BleAudio 5s: in=%ld sent=%ld dropped=%ld notify=%d congested=%d\n",
            g_aud_in, g_aud_sent, g_aud_drop, g_ble[1].notify, g_congested); fflush(stderr);
    g_aud_in = g_aud_sent = g_aud_drop = 0; last = now;
}

static void ble_sent(int status) {
    static int fails;
    if (!g_fly) return;
    if (status == GATT_CONGESTED) {
        status = 0; g_congested = 1; clock_gettime(CLOCK_MONOTONIC, &g_cong_t);
        g_gap = g_gap * 2 < 160 ? g_gap * 2 : 160;
    } else if (status == 0 && g_fly == &g_ble[0] && g_gap > CTRL_GAP_MS) g_gap -= 2;
    if (status == 0 && g_fly == &g_ble[1]) g_aud_sent += g_fly_len;
    if (status == 0) { g_fly->on -= g_fly_len; memmove(g_fly->ob, g_fly->ob + g_fly_len, (size_t)g_fly->on); }
    else if ((++fails % 50) == 1) { fprintf(stderr, "%s notify status 0x%x, resending (%d so far)\n", g_fly->label, status, fails); fflush(stderr); }
    g_fly = NULL;
    ble_flush();
}

static void ble_reset_out(void) {
    g_fly = NULL; g_congested = 0; g_gap = CTRL_GAP_MS;
    for (int i = 0; i < 2; i++) g_ble[i].on = 0;
}

/* Backend -> phone: queue what the backend sent. The main loop stops reading the
 * backend while ob is near full, so control bytes are never dropped. */
static void ble_pump(struct blech *c) {
    unsigned char b[BUFSZ];
    int n = (int)recv(c->peer, b, sizeof b, 0);
    if (n <= 0) { fprintf(stderr, "%s backend closed\n", c->label); fflush(stderr); ble_peer_close(c); return; }
    if (c == &g_ble[1]) { g_aud_in += n; ble_audio_stats(); }
    if (g_conn_id < 0 || !c->notify) { if (c == &g_ble[1]) g_aud_drop += n; return; }   /* nobody subscribed: drop */
    if (c->on + n > c->cap) {
        if (c == &g_ble[1]) g_aud_drop += c->on;
        /* ponytail: only audio gets here (control has backpressure); a gap is better than lag. The frame CRC resyncs. */
        if (g_fly == c) { g_fly = NULL; }
        c->on = 0;
    }
    memcpy(c->ob + c->on, b, (size_t)n); c->on += n;
    ble_flush();
}

/* Who gets flip4-audio: the claimed phone if it's there, else whichever phone is. */
static int audio_to_ble(int ble_claimed, int ble_ready, int s26_present) {
    return ble_claimed ? ble_ready : (!s26_present && ble_ready);
}

static int wait_adapter(int want, int ms) {
    for (int i = 0; i < ms / 50; i++) {
        if (g_adapter == want) return 0;
        usleep(50 * 1000);
    }
    return -1;
}

#ifndef BLE_SELFTEST
int main(int argc, char **argv) {
    const char *name = argc > 1 ? argv[1] : "bluetoothd_socket1";
    int lf = socket(AF_UNIX, SOCK_SEQPACKET, 0);
    struct sockaddr_un a;
    socklen_t len = abstract_addr(&a, name);
    if (bind(lf, (struct sockaddr *)&a, len) < 0) { perror("bind"); return 1; }
    if (listen(lf, 4) < 0) { perror("listen"); return 1; }
    fprintf(stderr, "btbridge listening @%s\n", name); fflush(stderr);

    /* Per gecko init: daemon connects command channel first, then notification. */
    g_cmd = accept(lf, NULL, NULL);
    fprintf(stderr, "cmd channel up\n"); fflush(stderr);
    g_ntf = accept(lf, NULL, NULL);
    fprintf(stderr, "ntf channel up\n"); fflush(stderr);

    if (socketpair(AF_UNIX, SOCK_SEQPACKET, 0, g_q) < 0) { perror("socketpair"); return 1; }
    pthread_t t; pthread_create(&t, NULL, ntf_thread, NULL); pthread_detach(t);

    /* Step 4/5: register Core, then Socket. payload [id][mode=0][maxClients=1 u32 LE] */
    unsigned char reg[6] = { SVC_CORE, 0x00, 0x01, 0x00, 0x00, 0x00 };
    if (cmd(SVC_SETUP, OP_REGISTER, reg, 6) < 0) { fprintf(stderr, "register core FAILED\n"); return 2; }
    reg[0] = SVC_SOCKET;
    if (cmd(SVC_SETUP, OP_REGISTER, reg, 6) < 0) { fprintf(stderr, "register socket FAILED\n"); return 2; }
    fprintf(stderr, "modules registered\n"); fflush(stderr);

    /* Enable the adapter and wait for the ON notification. */
    if (cmd(SVC_CORE, OP_ENABLE, NULL, 0) < 0) { fprintf(stderr, "enable cmd FAILED\n"); return 3; }
    if (wait_adapter(1, 8000) == 0)
        fprintf(stderr, "*** ADAPTER ON ***\n");
    else
        fprintf(stderr, "adapter did not report ON (state=%d)\n", g_adapter);
    fflush(stderr);

    if (g_adapter != 1) { fprintf(stderr, "adapter not ON, aborting listen\n"); return 3; }

    /* Make the controller connectable (page scan on) so the S26+ can page us.
     * Without this the adapter defaults to scan mode NONE -> incoming = PAGE_TIMEOUT.
     * SET_ADAPTER_PROPERTY payload: [type:u8=0x07][len:u16 LE=4][scanMode:i32 LE]. */
    unsigned char scan[7] = { PROP_SCAN_MODE, 0x04, 0x00, SCAN_CONNECTABLE, 0x00, 0x00, 0x00 };
    if (cmd(SVC_CORE, OP_SET_PROP, scan, 7) < 0)
        fprintf(stderr, "set scan mode FAILED (continuing)\n");
    else
        fprintf(stderr, "*** CONNECTABLE (page scan on) ***\n");
    fflush(stderr);

    /* Open the three RFCOMM server channels. */
    struct chan { const char *label; int lfd; } ch[3] = {
        { "Flip4BridgeControl", open_channel("Flip4BridgeControl", UUID_CONTROL) },
        { "Flip4BridgeAudio",   open_channel("Flip4BridgeAudio",   UUID_AUDIO)   },
        { "Flip4BridgeData",    open_channel("Flip4BridgeData",    UUID_DATA)    },
    };
    int opened = 0;
    for (int i = 0; i < 3; i++) if (ch[i].lfd >= 0) opened++;
    fprintf(stderr, "*** %d/3 CHANNELS LISTENING ***\n", opened); fflush(stderr);
    if (opened == 0) { fprintf(stderr, "no channels opened\n"); return 4; }

    /* The iPhone's way in, beside the S26's RFCOMM. Never fatal: RFCOMM carries on without it. */
    if (ble_setup() < 0) fprintf(stderr, "BLE: not available, RFCOMM only\n");
    fflush(stderr);

    /* Poll the listen fds (sock_connect_signal_t) and any accepted client fds.
     * A read on a listen fd that carries a transferred fd == an incoming connection. */
    int run_s = argc > 2 ? atoi(argv[2]) : 180;
    struct timespec t0; clock_gettime(CLOCK_MONOTONIC, &t0);
    /* Each client is an accepted RFCOMM data socket (cfd). For the Control channel
     * we also open a TCP splice (peer) to the on-device agent; Audio/Data have no
     * consumer yet (peer=-1) so we drain-and-drop to avoid wedging the S26+ side. */
    struct client cl[16]; int nclients = 0;

    time_t last_audio_try = 0;
    for (;;) {
        /* Call audio arbiter. flip4-audio feeds one phone; it goes to the one that last
         * answered or dialed (the agent's BLE_AUDIO_FLAG), else to whichever phone is there.
         * The loser's channel stays connected, its bytes dropped. Close before open, so
         * flip4-audio's worker for the old phone exits and it accepts the new one. */
        {
            int s26 = -1;
            for (int i = 0; i < nclients; i++)
                if (cl[i].cfd >= 0 && cl[i].label == ch[1].label) s26 = i;
            int ble_ready = g_conn_id >= 0 && g_ble[1].notify;
            int to_ble = audio_to_ble(access(BLE_AUDIO_FLAG, F_OK) == 0, ble_ready, s26 >= 0);
            time_t now_s = time(NULL);
            if (to_ble) {
                if (s26 >= 0 && cl[s26].peer >= 0) {
                    close(cl[s26].peer); cl[s26].peer = -1;
                    fprintf(stderr, "*** CALL AUDIO -> iPhone (BLE) ***\n"); fflush(stderr);
                }
                if (g_ble[1].peer < 0 && now_s != last_audio_try) { last_audio_try = now_s; ble_peer_open(&g_ble[1]); }
            } else {
                if (g_ble[1].peer >= 0) {
                    ble_peer_close(&g_ble[1]);
                    fprintf(stderr, "*** CALL AUDIO -> S26 (RFCOMM) ***\n"); fflush(stderr);
                }
                if (s26 >= 0 && cl[s26].peer < 0 && now_s != last_audio_try) {
                    last_audio_try = now_s;   /* at most one try a second if flip4-audio is down */
                    cl[s26].peer = connect_local(8112, 0);
                    fprintf(stderr, "Flip4BridgeAudio splice -> 127.0.0.1:8112 peer=%d%s\n",
                            cl[s26].peer, cl[s26].peer < 0 ? " (handler not up!)" : "");
                    fflush(stderr);
                }
            }
        }
        struct pollfd pfd[3 + 16 * 2 + 3]; int map[3 + 16 * 2 + 3]; int np = 0;
        pfd[np].fd = g_q[0]; pfd[np].events = POLLIN; map[np] = 300; np++;
        if (g_congested) {   /* the uncongested ntf (0xad) may never come if we inferred it from 0x8f */
            if (ms_since(&g_cong_t) > 500) g_congested = 0;
        }
        if (g_fly) {   /* a verdict that never came: resend rather than stall forever */
            if (ms_since(&g_fly_t) > 2000) ble_sent(-1);
        }
        ble_flush();
        for (int i = 0; i < 2; i++) if (g_ble[i].peer >= 0 && (i == 1 || g_ble[i].on + BUFSZ <= g_ble[i].cap)) {
            pfd[np].fd = g_ble[i].peer; pfd[np].events = POLLIN; map[np] = 400 + i; np++;
        }
        for (int i = 0; i < 3; i++) if (ch[i].lfd >= 0) {
            pfd[np].fd = ch[i].lfd; pfd[np].events = POLLIN; map[np] = i; np++;
        }
        for (int i = 0; i < nclients; i++) {
            if (cl[i].cfd >= 0)  { pfd[np].fd = cl[i].cfd;  pfd[np].events = POLLIN; map[np] = 100 + i; np++; }
            if (cl[i].peer >= 0) { pfd[np].fd = cl[i].peer; pfd[np].events = POLLIN; map[np] = 200 + i; np++; }
        }
        struct timespec now; clock_gettime(CLOCK_MONOTONIC, &now);
        if (now.tv_sec - t0.tv_sec >= run_s) { fprintf(stderr, "run window elapsed\n"); break; }
        int wait = 250;               /* also the arbiter's tick: a claim lands within 250 ms */
        if (g_ble[0].on && !g_fly && !g_congested && g_conn_id >= 0) {   /* wake for the next paced chunk */
            long left = g_gap - ms_since(&g_ctrl_t);
            wait = left < 1 ? 10 : (int)left;   /* overdue = the send just failed */
        }
        int r = poll(pfd, np, wait);
        if (r < 0) { if (errno == EINTR) continue; perror("poll"); break; }
        if (r == 0) continue;
        for (int k = 0; k < np; k++) {
            if (!(pfd[k].revents & (POLLIN | POLLHUP | POLLERR))) continue;
            if (map[k] == 300) {
                unsigned char b[BUFSZ]; int svc, op;
                int n = q_pop(&svc, &op, b, 0);
                if (n >= 0) ble_handle(svc, op, b, n);
                continue;
            }
            if (map[k] >= 400) {
                /* the fd may have been closed by ble_handle earlier in this pass */
                if (g_ble[map[k] - 400].peer == pfd[k].fd) ble_pump(&g_ble[map[k] - 400]);
                continue;
            }
            if (map[k] < 100) {
                /* listen fd: channel signal or incoming connection */
                unsigned char b[BUFSZ]; int nf, fds[MAXFDS];
                int n = read_raw(pfd[k].fd, b, sizeof(b), &nf, fds);
                int ci = map[k];
                if (n <= 0) { fprintf(stderr, "listen %s closed\n", ch[ci].label); ch[ci].lfd = -1; continue; }
                logp("LSN", 0, 0, b, n, nf);
                if (nf > 0 && nclients < 16) {
                    /* bd_addr at b[2..7] per sock_connect_signal_t */
                    fprintf(stderr, "*** %s: CLIENT CONNECTED %02x:%02x:%02x:%02x:%02x:%02x fd=%d ***\n",
                            ch[ci].label, b[2], b[3], b[4], b[5], b[6], b[7], fds[0]);
                    /* Each channel splices to its on-device handler's loopback server:
                     * Control->agent(chrome), Audio->flip4-audio, Data->flip4-data. */
                    static const int PORTS[3] = { AGENT_PORT, 8112, 8113 };
                    /* Audio is left unconnected here: the arbiter below gives flip4-audio
                     * to whichever phone owns the call. */
                    int peer = ci == 1 ? -1 : connect_local(PORTS[ci], 0);
                    if (ci != 1)
                        fprintf(stderr, "%s splice -> 127.0.0.1:%d peer=%d%s\n",
                                ch[ci].label, PORTS[ci], peer, peer < 0 ? " (handler not up!)" : "");
                    cl[nclients].cfd = fds[0]; cl[nclients].peer = peer;
                    cl[nclients].label = ch[ci].label; cl[nclients].stripped = 0;
                    nclients++;
                    fflush(stderr);
                } else {
                    fprintf(stderr, "%s listening (channel signal)\n", ch[ci].label); fflush(stderr);
                }
            } else if (map[k] < 200) {
                /* RFCOMM client -> agent */
                int i = map[k] - 100;
                unsigned char b[BUFSZ];
                int n = (int)recv(cl[i].cfd, b, sizeof(b), 0);
                if (n <= 0) { fprintf(stderr, "%s client closed\n", cl[i].label); close_client(&cl[i]); continue; }
                int off = 0;
                /* drop the one leading sock_connect_signal_t (size i16 LE = 0x0014) */
                if (!cl[i].stripped) {
                    cl[i].stripped = 1;
                    if (n >= 2 && b[0] == 0x14 && b[1] == 0x00) off = (n >= 20) ? 20 : n;
                }
                if (off < n && cl[i].peer >= 0) {
                    if (write_all(cl[i].peer, b + off, n - off) < 0) { close_client(&cl[i]); }
                }
            } else {
                /* agent -> RFCOMM client */
                int i = map[k] - 200;
                unsigned char b[BUFSZ];
                int n = (int)recv(cl[i].peer, b, sizeof(b), 0);
                if (n <= 0) { fprintf(stderr, "%s agent closed\n", cl[i].label); close_client(&cl[i]); continue; }
                if (write_all(cl[i].cfd, b, n) < 0) { close_client(&cl[i]); }
            }
        }
    }
    fprintf(stderr, "bridge exiting (clients seen: %d)\n", nclients); fflush(stderr);
    return 0;
}
#else
/* Host check of the GATT byte layouts (a wrong offset fails silently on the device).
 * Build: cc -DBLE_SELFTEST -o bt btbridge.c -lpthread && ./bt */
#include <assert.h>
int main(void) {
    struct pk k = { .n = 0 };
    db_el(&k, UUID_BLE_CTRL, 3, PROP_WNR_W_NOTIFY, PERM_W_ENC);
    assert(k.n == 31);                                   /* gecko sizes elements at 31 bytes */
    assert(k.b[2] == 0xa1 && k.b[17] == 0x11);           /* GATT UUID big-endian */
    assert(k.b[18] == 3 && k.b[28] == 0x1c && k.b[29] == 0x20 && k.b[30] == 0);
    /* service-added parse: handle sits at element offset 22 */
    unsigned char el[31] = { 0 }; el[22] = 0x2a; el[23] = 0x00;
    assert(g16(el + 22) == 0x2a);
    /* SSP request tail: ...[variant][passkey LE] */
    unsigned char ssp[6 + 249 + 4 + 1 + 4] = { 0 };
    int n = sizeof ssp; ssp[n - 5] = 2; ssp[n - 4] = 0x40; ssp[n - 3] = 0xe2; ssp[n - 2] = 0x01;
    assert(ssp[n - 5] == 2 && g32(ssp + n - 4) == 123456);
    struct pk adv = { .n = 0 };
    p8(&adv, 2); p8(&adv, 0x01); p8(&adv, 0x06); p8(&adv, 17); p8(&adv, 0x07); puuid_le(&adv, UUID_BLE_SVC);
    assert(adv.n == 21 && adv.b[5] == 0x10 && adv.b[20] == 0xa1);   /* fits legacy 31-byte adv */
    /* audio arbiter: claim wins when present, otherwise fall back to who's there */
    assert(audio_to_ble(1, 1, 1) == 1);   /* iPhone answered, both up -> iPhone */
    assert(audio_to_ble(1, 0, 1) == 0);   /* iPhone answered but gone -> S26 */
    assert(audio_to_ble(0, 1, 1) == 0);   /* S26 answered, both up -> S26 */
    assert(audio_to_ble(0, 1, 0) == 1);   /* S26 claim but S26 gone -> iPhone */
    assert(audio_to_ble(0, 0, 0) == 0);
    /* the iPhone's CCCD write exactly as the daemon delivered it (2026-12-17 log) */
    unsigned char w[] = { 4,0,0,0, 1,0,0,0, 0x6a,0xf5,0x52,0x1d,0x21,0xb7, 0x2b,0,0,0, 0,0,0,0, 2,0,0,0, 1, 0, 1, 0 };
    struct gatt_req r;
    assert(ble_parse_req(1, w, sizeof w, &r) == 0);
    assert(r.conn == 4 && r.trans == 1 && r.h == 0x2b && r.off == 0 && r.len == 2 && r.need_rsp == 1 && r.v[0] == 1);
    assert(ble_parse_req(1, w, sizeof w - 1, &r) < 0);   /* truncated value */
    unsigned char rd[] = { 4,0,0,0, 7,0,0,0, 0,0,0,0,0,0, 0x2e,0,0,0, 0,0,0,0, 0 };
    assert(ble_parse_req(0, rd, sizeof rd, &r) == 0 && r.h == 0x2e && r.trans == 7);
    /* flow control: one in flight, bytes kept until success, resent on failure, audio first */
    g_conn_id = 4; g_mtu = 23; g_srv_if = 4;
    memcpy(g_ble[0].ob, "0123456789012345678901234", 25); g_ble[0].on = 25;
    ble_flush(); assert(!g_fly && g_ble[0].on == 25);              /* no daemon here: send fails, bytes kept */
    g_fly = &g_ble[0]; g_fly_len = 20; ble_sent(0x81); assert(!g_fly && g_ble[0].on == 25);   /* failure: resend */
    g_fly = &g_ble[0]; g_fly_len = 20; ble_sent(0); assert(g_ble[0].on == 5 && g_ble[0].ob[0] == '0');
    /* pacing: control waits out its gap, audio never does */
    clock_gettime(CLOCK_MONOTONIC, &g_ctrl_t); assert(ble_next() == NULL);
    memcpy(g_ble[1].ob, "A", 1); g_ble[1].on = 1; assert(ble_next() == &g_ble[1]);
    g_ble[1].on = 0; g_ctrl_t.tv_sec -= 1; assert(ble_next() == &g_ble[0]);
    g_ble[1].on = 1;
    g_congested = 1; g_fly = NULL; ble_flush(); assert(!g_fly);    /* congested: hold */
    g_congested = 0; g_ble[0].on = 25; g_fly = &g_ble[0]; g_fly_len = 20;
    ble_sent(GATT_CONGESTED); assert(g_ble[0].on == 5 && g_congested);   /* 0x8f = sent, then pause: no resend */
    assert(g_gap == 2 * CTRL_GAP_MS);                              /* congestion slows control down... */
    g_congested = 0; g_ble[0].on = 25; g_fly = &g_ble[0]; g_fly_len = 20;
    ble_sent(0); assert(g_gap == 2 * CTRL_GAP_MS - 2);             /* ...and clean sends speed it back up */
    puts("btbridge BLE selftest ok");
    return 0;
}
#endif
