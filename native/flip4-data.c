/*
 * flip4-data — Flip 4 (KaiOS, root) data-tunnel terminator.
 *
 * btbridge raw-splices the RFCOMM Data channel (UUID_DATA) to us on 127.0.0.1:8113.
 * The S26+ VpnService captures all its IPv4 traffic and sends each packet as
 * PacketFrame(TUN_IP_PACKET, ipbytes). We inject those into a tun device and let the
 * Flip 4 kernel NAT them out the cellular iface (rmnet_data1); reply packets read back
 * off the tun are framed and sent to the S26+, which writes them to its own tun.
 *
 * No userspace TCP/IP stack: the kernel does the NAT. (PacketProxyEngine.java, the old
 * unprivileged-APK design, is dead — we have root here.)
 *
 * Wi-Fi fast path (routing model A): the S26 can instead relay the same raw IPv4 packets
 * over UDP to the SoftAP gateway (:8114). We inject those into the SAME tun, so the kernel
 * NAT and reply path are shared with the BT channel. One raw IP packet per datagram; a
 * 0-byte datagram is a keepalive. Replies prefer the Wi-Fi peer while fresh, else the BT
 * splice — which tracks the S26's own fallback to BT on teardown/assoc-loss.
 *
 * Build: armv7a-linux-androideabi21-clang -O2 -o flip4-data flip4-data.c   (bionic has pthread in libc)
 * Run:   flip4-data [rmnet_iface=rmnet_data1] [port=8113] [wifi_port=8114]   (as root)
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <time.h>
#include <net/if.h>
#include <linux/if_tun.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <netinet/in.h>
#include "pframe.h"

#define TUN_NAME   "flip4tun0"
#define TUN_LOCAL  "10.66.0.1"   /* gateway the S26+ VpnService points at */
#define TUN_CIDR   "10.66.0.1/24"
#define TUN_SUBNET "10.66.0.0/24"
#define RT_TABLE   "251"         /* private table for forwarded tunnel traffic */

static int g_tun = -1;
static int g_client = -1;
static uint32_t g_seq = 0;
static pthread_mutex_t g_wmx = PTHREAD_MUTEX_INITIALIZER;

/* Wi-Fi fast-path relay (model A). A raw IPv4 packet per UDP datagram goes straight to the
 * tun; a 0-byte datagram is a keepalive (refreshes the peer so replies route to Wi-Fi).
 * Replies prefer the Wi-Fi peer while it is fresh, else fall back to the BT splice. */
#define WIFI_FRESH_SECS 8
static int g_wudp = -1;
static struct sockaddr_in g_wpeer;
static int g_wpeer_valid = 0;
static time_t g_wlast = 0;

static void sh(const char *fmt, ...) {
    char cmd[512]; va_list ap; va_start(ap, fmt);
    vsnprintf(cmd, sizeof cmd, fmt, ap); va_end(ap);
    int rc = system(cmd);
    fprintf(stderr, "  $ %s  -> %d\n", cmd, rc);
}

static int tun_open(void) {
    int fd = open("/dev/tun", O_RDWR);
    if (fd < 0) { perror("open /dev/tun"); return -1; }
    struct ifreq ifr; memset(&ifr, 0, sizeof ifr);
    ifr.ifr_flags = IFF_TUN | IFF_NO_PI;          /* raw IPv4, matches S26 VpnService */
    strncpy(ifr.ifr_name, TUN_NAME, IFNAMSIZ - 1);
    if (ioctl(fd, TUNSETIFF, &ifr) < 0) { perror("TUNSETIFF"); close(fd); return -1; }
    return fd;
}

/* Find the Flip 4's real internet egress: iface + gateway from `ip route get`.
 * (The active cellular PDN is not fixed — it was rmnet_data2 via 192.0.0.7, not
 * rmnet_data1 — so detect it rather than hardcode.) */
static void detect_egress(char *ifbuf, char *gwbuf) {
    ifbuf[0] = gwbuf[0] = '\0';
    FILE *f = popen("ip route get 1.1.1.1 2>/dev/null", "r");
    if (!f) return;
    char line[512];
    if (fgets(line, sizeof line, f)) {
        char *v = strstr(line, "via "); if (v) sscanf(v + 4, "%63s", gwbuf);
        char *d = strstr(line, "dev "); if (d) sscanf(d + 4, "%63s", ifbuf);
    }
    pclose(f);
}

/* Kernel NAT: bring tun up, masquerade out the detected cellular egress, force the
 * FORWARD accepts to the TOP of the chain (Android stacks drop chains ahead of any
 * append), route forwarded tunnel traffic out via the real gateway, and — the piece
 * that live traffic exposed — add a high-priority rule so replies destined to the tun
 * subnet consult the main table (Android policy routing otherwise sends them back out
 * the cellular default and they're unreachable). */
static void nat_setup(const char *fallback_if) {
    char egif[64], gw[64];
    detect_egress(egif, gw);
    if (!egif[0]) { strncpy(egif, fallback_if, sizeof egif - 1); egif[sizeof egif - 1] = '\0'; }
    fprintf(stderr, "[nat] egress if=%s gw=%s\n", egif, gw[0] ? gw : "(none)");

    sh("ip addr add %s dev %s 2>/dev/null", TUN_CIDR, TUN_NAME);
    sh("ip link set %s up", TUN_NAME);
    sh("echo 1 > /proc/sys/net/ipv4/ip_forward");
    sh("iptables -t nat -C POSTROUTING -o %s -j MASQUERADE 2>/dev/null"
       " || iptables -t nat -A POSTROUTING -o %s -j MASQUERADE", egif, egif);
    sh("iptables -C FORWARD -i %s -o %s -j ACCEPT 2>/dev/null"
       " || iptables -I FORWARD 1 -i %s -o %s -j ACCEPT", TUN_NAME, egif, TUN_NAME, egif);
    sh("iptables -C FORWARD -i %s -o %s -j ACCEPT 2>/dev/null"
       " || iptables -I FORWARD 1 -i %s -o %s -j ACCEPT", egif, TUN_NAME, egif, TUN_NAME);
    if (gw[0]) sh("ip route replace default via %s dev %s table %s", gw, egif, RT_TABLE);
    else       sh("ip route replace default dev %s table %s", egif, RT_TABLE);
    sh("ip rule add iif %s lookup %s 2>/dev/null", TUN_NAME, RT_TABLE);
    sh("ip rule | grep -q 'to %s lookup main' || ip rule add to %s lookup main pref 100",
       TUN_SUBNET, TUN_SUBNET);

    /* TTL normalize: rewrite the TTL of every forwarded tunnel packet to 64 so
     * the carrier can't fingerprint the extra tethering hop. iptables on this build lacks the
     * TTL/HL target, so use nft on the forward hook for iif=tun — covers BOTH the BT and Wi-Fi
     * paths (both feed flip4tun0). Best-effort: silent if nft is absent. */
    sh("nft add table ip f4ttl 2>/dev/null; "
       "nft 'add chain ip f4ttl fwd { type filter hook forward priority 0 ; }' 2>/dev/null; "
       "nft 'add rule ip f4ttl fwd iifname \"%s\" ip ttl set 64' 2>/dev/null", TUN_NAME);
}

/* tun -> S26+: frame each reply IP packet as TUN_IP_PACKET and send to the splice. */
static void *tun_reader(void *arg) {
    (void)arg;
    uint8_t ip[2048], frame[PF_HDR + 2048 + PF_TRAIL];
    for (;;) {
        int n = read(g_tun, ip, sizeof ip);
        if (n <= 0) { if (errno == EINTR) continue; break; }
        pthread_mutex_lock(&g_wmx);
        if (g_wpeer_valid && time(NULL) - g_wlast <= WIFI_FRESH_SECS && g_wudp >= 0) {
            sendto(g_wudp, ip, n, 0, (struct sockaddr *)&g_wpeer, sizeof g_wpeer);  /* raw IP, no frame */
        } else if (g_client >= 0) {
            int fl = pf_build(PT_TUN_IP_PACKET, g_seq++, ip, n, frame);
            int o = 0; while (o < fl) { int w = send(g_client, frame + o, fl - o, MSG_NOSIGNAL);
                if (w <= 0) break; o += w; }
        }
        pthread_mutex_unlock(&g_wmx);
    }
    return NULL;
}

/* S26+ -> tun: write each inbound IP packet into the kernel. */
static void on_frame(void *ud, uint8_t type, uint32_t seq, const uint8_t *pl, int plen) {
    (void)ud; (void)seq;
    if (type == PT_TUN_IP_PACKET && plen > 0) {
        if (write(g_tun, pl, plen) < 0 && errno != EAGAIN)
            fprintf(stderr, "[data] tun write failed: %s\n", strerror(errno));
    }
    /* PT_TUN_KEEPALIVE: nothing to do */
}

/* Wi-Fi UDP relay: one raw IPv4 packet per datagram -> tun; 0-byte datagram = keepalive. */
static void *wifi_relay(void *arg) {
    int port = *(int *)arg;
    g_wudp = socket(AF_INET, SOCK_DGRAM, 0);
    if (g_wudp < 0) { perror("wifi udp socket"); return NULL; }
    int one = 1; setsockopt(g_wudp, SOL_SOCKET, SO_REUSEADDR, &one, sizeof one);
    struct sockaddr_in a; memset(&a, 0, sizeof a);
    a.sin_family = AF_INET; a.sin_port = htons(port);
    a.sin_addr.s_addr = htonl(INADDR_ANY);           /* reachable on the SoftAP gw */
    if (bind(g_wudp, (struct sockaddr *)&a, sizeof a) < 0) {
        perror("wifi udp bind"); close(g_wudp); g_wudp = -1; return NULL;
    }
    fprintf(stderr, "[data] wifi relay listening on udp/%d\n", port);
    uint8_t pkt[2048];
    for (;;) {
        struct sockaddr_in from; socklen_t fl = sizeof from;
        int n = recvfrom(g_wudp, pkt, sizeof pkt, 0, (struct sockaddr *)&from, &fl);
        if (n < 0) { if (errno == EINTR) continue; break; }
        pthread_mutex_lock(&g_wmx);
        g_wpeer = from; g_wpeer_valid = 1; g_wlast = time(NULL);
        pthread_mutex_unlock(&g_wmx);
        if (n > 0 && write(g_tun, pkt, n) < 0 && errno != EAGAIN)
            fprintf(stderr, "[data] wifi->tun write failed: %s\n", strerror(errno));
    }
    return NULL;
}

int main(int argc, char **argv) {
    const char *rmnet = argc > 1 ? argv[1] : "rmnet_data1";
    int port = argc > 2 ? atoi(argv[2]) : 8113;
    static int wport; wport = argc > 3 ? atoi(argv[3]) : 8114;

    g_tun = tun_open();
    if (g_tun < 0) return 1;
    nat_setup(rmnet);
    fprintf(stderr, "[data] tun %s up as %s\n", TUN_NAME, TUN_LOCAL);

    pthread_t th; pthread_create(&th, NULL, tun_reader, NULL); pthread_detach(th);
    pthread_t wth; pthread_create(&wth, NULL, wifi_relay, &wport); pthread_detach(wth);

    int ls = socket(AF_INET, SOCK_STREAM, 0);
    int one = 1; setsockopt(ls, SOL_SOCKET, SO_REUSEADDR, &one, sizeof one);
    struct sockaddr_in a; memset(&a, 0, sizeof a);
    a.sin_family = AF_INET; a.sin_port = htons(port);
    a.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    if (bind(ls, (struct sockaddr *)&a, sizeof a) < 0) { perror("bind"); return 1; }
    if (listen(ls, 1) < 0) { perror("listen"); return 1; }
    fprintf(stderr, "[data] listening on 127.0.0.1:%d\n", port);

    for (;;) {
        int c = accept(ls, NULL, NULL);
        if (c < 0) { if (errno == EINTR) continue; break; }
        fprintf(stderr, "[data] splice connected\n");
        pthread_mutex_lock(&g_wmx); g_client = c; pthread_mutex_unlock(&g_wmx);
        static pf_parser p; p.used = 0;
        uint8_t buf[4096];
        for (;;) {
            int n = (int)recv(c, buf, sizeof buf, 0);
            if (n <= 0) break;
            pf_push(&p, buf, n, on_frame, NULL);
        }
        pthread_mutex_lock(&g_wmx); g_client = -1; pthread_mutex_unlock(&g_wmx);
        close(c);
        fprintf(stderr, "[data] splice closed\n");
    }
    return 0;
}
