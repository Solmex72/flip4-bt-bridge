/*
 * flip4-ttlproxy — transparent TCP proxy that re-originates tethered flows.
 *
 * Why: this T-Mobile line throttles tethered (forwarded) traffic, detected by
 * the decremented TTL (phone-native = 64, forwarded = 63). This kernel has no
 * iptables TTL/HL target, no nft, and no loadable module to rewrite it, and
 * ANY forwarding path decrements the hop count. The only way to make tethered
 * traffic look native is to NOT forward it: terminate the client's TCP
 * connection here and open our OWN outbound socket. Our socket's packets are
 * locally generated, so they egress at the host default TTL (64) — native.
 *
 * Clients are redirected here by:
 *   iptables -t nat -A PREROUTING -i wlan2 -p tcp ! -d 192.168.49.0/24 \
 *            -j REDIRECT --to-ports 8120
 * REDIRECT stashes the real destination in conntrack; SO_ORIGINAL_DST recovers
 * it. UDP (QUIC/443) can't be re-originated this cheaply, so it's REJECTed in
 * FORWARD to force browsers onto TCP, which this proxy accelerates.
 *
 * v4 only — hotspot clients get a v4 lease; no v6 is offered.
 *
 * Build: armv7a-linux-androideabi21-clang -O2 -o flip4-ttlproxy flip4-ttlproxy.c
 */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <netinet/in.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>
#include <linux/netfilter_ipv4.h>  /* SO_ORIGINAL_DST */

#define PORT 8120
#define BUF  65536

/* Pump bytes both ways until either side closes.
 * ponytail: closes both directions on the first EOF (no half-close). Fine for
 * HTTP(S); add shutdown()-based half-close if a protocol needs it. */
static void splice_loop(int a, int b) {
    struct pollfd p[2];
    char buf[BUF];
    p[0].fd = a; p[1].fd = b;
    for (;;) {
        p[0].events = POLLIN; p[1].events = POLLIN;
        p[0].revents = p[1].revents = 0;
        if (poll(p, 2, -1) < 0) { if (errno == EINTR) continue; return; }
        for (int i = 0; i < 2; i++) {
            if (p[i].revents & (POLLIN | POLLHUP | POLLERR)) {
                int from = p[i].fd, to = p[1 - i].fd;
                ssize_t n = read(from, buf, sizeof buf);
                if (n <= 0) return;
                for (ssize_t off = 0; off < n; ) {
                    ssize_t w = write(to, buf + off, n - off);
                    if (w <= 0) return;
                    off += w;
                }
            }
        }
    }
}

/* ponytail: thread-per-connection. A flip-phone hotspot has a handful of
 * clients; switch to epoll only if conn count climbs into the hundreds. */
static void *handle(void *arg) {
    int c = (int)(intptr_t)arg;
    struct sockaddr_in dst;
    socklen_t dl = sizeof dst;
    if (getsockopt(c, SOL_IP, SO_ORIGINAL_DST, &dst, &dl) < 0) { close(c); return NULL; }

    int s = socket(AF_INET, SOCK_STREAM, 0);
    if (s < 0) { close(c); return NULL; }
    /* Mark our own outbound so a REDIRECT rule can exclude it and never loop
     * back into us (`-m mark ! --mark 0x1`). Harmless if marks are unused. */
    int mark = 1; setsockopt(s, SOL_SOCKET, SO_MARK, &mark, sizeof mark);
    if (connect(s, (struct sockaddr *)&dst, sizeof dst) < 0) { close(s); close(c); return NULL; }

    char ip[16];
    inet_ntop(AF_INET, &dst.sin_addr, ip, sizeof ip);
    fprintf(stderr, "proxy %s:%d\n", ip, ntohs(dst.sin_port)); fflush(stderr);

    splice_loop(c, s);
    close(s); close(c);
    return NULL;
}

int main(void) {
    signal(SIGPIPE, SIG_IGN);
    int s = socket(AF_INET, SOCK_STREAM, 0);
    int one = 1; setsockopt(s, SOL_SOCKET, SO_REUSEADDR, &one, sizeof one);
    struct sockaddr_in a = {0};
    a.sin_family = AF_INET;
    a.sin_port = htons(PORT);
    a.sin_addr.s_addr = htonl(INADDR_ANY);
    if (bind(s, (struct sockaddr *)&a, sizeof a) < 0) { perror("bind"); return 1; }
    listen(s, 128);
    fprintf(stderr, "flip4-ttlproxy on :%d\n", PORT); fflush(stderr);

    for (;;) {
        int c = accept(s, NULL, NULL);
        if (c < 0) continue;
        pthread_t t;
        if (pthread_create(&t, NULL, handle, (void *)(intptr_t)c) != 0) { close(c); continue; }
        pthread_detach(t);
    }
}
