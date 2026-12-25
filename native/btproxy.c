/*
 * btproxy — transparent MITM splice for the KaiOS bluetoothd <-> b2g link.
 *
 * Topology on the Flip 4 (confirmed): b2g LISTENS on abstract SOCK_SEQPACKET
 * socket @bluetoothd_socket2@ and the real /system/bin/bluetoothd CONNECTS to
 * it (two connections: command + notification). bluetoothd picks its target
 * with `-a <name>`, so we interpose like this:
 *
 *     real bluetoothd  --connect-->  [btproxy listens @DOWN@]
 *     btproxy          --connect-->  [b2g listens @UP@ = bluetoothd_socket2]
 *
 * Launch the real daemon with `-a <DOWN>` and it lands on us; we open the
 * matching connection to b2g and splice bytes + SCM_RIGHTS fds in both
 * directions, logging every PDU. Phase 1 is a faithful pass-through so the
 * phone's own Bluetooth keeps working while we learn the wire format; phase 2
 * adds command injection to open our three RFCOMM channels.
 *
 * Build:  armv7a-linux-androideabi21-clang -O2 -o btproxy btproxy.c
 * Run:    btproxy [UP=bluetoothd_socket2] [DOWN=bluetoothd_mitm]  2>log
 *
 * ponytail: thread-per-connection relay, one global log mutex. Fine for the
 *   2 connections bluetoothd opens; revisit only if channel count grows.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <poll.h>
#include <pthread.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#include <sys/socket.h>
#include <sys/un.h>

#define SOCKTYPE   SOCK_SEQPACKET   /* /proc/net/unix reported type 0005 */
#define MAXFDS     16
#define BUFSZ      8192

static pthread_mutex_t logmx = PTHREAD_MUTEX_INITIALIZER;

/* Fill an abstract-namespace sockaddr_un ("\0name"); returns addrlen. */
static socklen_t abstract_addr(struct sockaddr_un *a, const char *name) {
    memset(a, 0, sizeof(*a));
    a->sun_family = AF_UNIX;
    a->sun_path[0] = '\0';
    size_t n = strlen(name);
    memcpy(a->sun_path + 1, name, n);
    /* KaiOS bluetoothd includes a trailing NUL in the abstract name's
     * addrlen (shows as a trailing '@' in /proc/net/unix), so match it. */
    return (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + n + 1);
}

static int connect_to(const char *name) {
    int fd = socket(AF_UNIX, SOCKTYPE, 0);
    if (fd < 0) return -1;
    struct sockaddr_un a;
    socklen_t len = abstract_addr(&a, name);
    if (connect(fd, (struct sockaddr *)&a, len) < 0) { close(fd); return -1; }
    return fd;
}

static int listen_on(const char *name) {
    int fd = socket(AF_UNIX, SOCKTYPE, 0);
    if (fd < 0) return -1;
    struct sockaddr_un a;
    socklen_t len = abstract_addr(&a, name);
    if (bind(fd, (struct sockaddr *)&a, len) < 0) { perror("bind"); close(fd); return -1; }
    if (listen(fd, 4) < 0) { perror("listen"); close(fd); return -1; }
    return fd;
}

static void hexlog(const char *dir, const unsigned char *buf, ssize_t n, int nfds) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    pthread_mutex_lock(&logmx);
    fprintf(stderr, "%ld.%03ld %s len=%zd fds=%d:",
            (long)ts.tv_sec, ts.tv_nsec / 1000000L, dir, n, nfds);
    ssize_t lim = n < 96 ? n : 96;
    for (ssize_t i = 0; i < lim; i++) fprintf(stderr, " %02x", buf[i]);
    if (n > lim) fprintf(stderr, " ...");
    fputc('\n', stderr);
    pthread_mutex_unlock(&logmx);
    fflush(stderr);
}

/* Move one SEQPACKET message src->dst, carrying any SCM_RIGHTS fds. */
static int pump(int src, int dst, const char *dir) {
    unsigned char buf[BUFSZ];
    char cbuf[CMSG_SPACE(sizeof(int) * MAXFDS)];
    struct iovec iov = { buf, sizeof(buf) };
    struct msghdr msg = { 0 };
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = cbuf;
    msg.msg_controllen = sizeof(cbuf);

    ssize_t n = recvmsg(src, &msg, 0);
    if (n <= 0) return -1;

    int fds[MAXFDS];
    int nfds = 0;
    for (struct cmsghdr *c = CMSG_FIRSTHDR(&msg); c; c = CMSG_NXTHDR(&msg, c)) {
        if (c->cmsg_level == SOL_SOCKET && c->cmsg_type == SCM_RIGHTS) {
            nfds = (int)((c->cmsg_len - CMSG_LEN(0)) / sizeof(int));
            if (nfds > MAXFDS) nfds = MAXFDS;
            memcpy(fds, CMSG_DATA(c), nfds * sizeof(int));
        }
    }
    hexlog(dir, buf, n, nfds);

    struct iovec oiov = { buf, (size_t)n };
    struct msghdr omsg = { 0 };
    omsg.msg_iov = &oiov;
    omsg.msg_iovlen = 1;
    char ocbuf[CMSG_SPACE(sizeof(int) * MAXFDS)];
    if (nfds > 0) {
        omsg.msg_control = ocbuf;
        omsg.msg_controllen = CMSG_SPACE(sizeof(int) * nfds);
        struct cmsghdr *oc = CMSG_FIRSTHDR(&omsg);
        oc->cmsg_level = SOL_SOCKET;
        oc->cmsg_type = SCM_RIGHTS;
        oc->cmsg_len = CMSG_LEN(sizeof(int) * nfds);
        memcpy(CMSG_DATA(oc), fds, sizeof(int) * nfds);
        omsg.msg_controllen = oc->cmsg_len;
    }
    ssize_t w = sendmsg(dst, &omsg, MSG_NOSIGNAL);
    for (int i = 0; i < nfds; i++) close(fds[i]); /* dst dup'd them */
    return w < 0 ? -1 : 0;
}

struct pair { int daemon_fd; int b2g_fd; int idx; };

static void *pair_thread(void *arg) {
    struct pair *p = arg;
    char d2b[16], b2d[16];
    snprintf(d2b, sizeof d2b, "D->B[%d]", p->idx);
    snprintf(b2d, sizeof b2d, "B->D[%d]", p->idx);
    struct pollfd pf[2] = {
        { p->daemon_fd, POLLIN, 0 },
        { p->b2g_fd,    POLLIN, 0 },
    };
    for (;;) {
        if (poll(pf, 2, -1) < 0) { if (errno == EINTR) continue; break; }
        if (pf[0].revents & POLLIN) if (pump(p->daemon_fd, p->b2g_fd, d2b) < 0) break;
        if (pf[1].revents & POLLIN) if (pump(p->b2g_fd, p->daemon_fd, b2d) < 0) break;
        if ((pf[0].revents | pf[1].revents) & (POLLHUP | POLLERR | POLLNVAL)) break;
    }
    close(p->daemon_fd);
    close(p->b2g_fd);
    pthread_mutex_lock(&logmx);
    fprintf(stderr, "-- pair[%d] closed\n", p->idx);
    pthread_mutex_unlock(&logmx);
    free(p);
    return NULL;
}

int main(int argc, char **argv) {
    const char *up   = argc > 1 ? argv[1] : "bluetoothd_socket2";
    const char *down = argc > 2 ? argv[2] : "bluetoothd_mitm";

    int lfd = listen_on(down);
    if (lfd < 0) { fprintf(stderr, "listen @%s failed\n", down); return 1; }
    fprintf(stderr, "btproxy up: listening @%s, will connect @%s\n", down, up);
    fflush(stderr);

    int idx = 0;
    for (;;) {
        int dfd = accept(lfd, NULL, NULL);
        if (dfd < 0) { if (errno == EINTR) continue; perror("accept"); break; }
        int bfd = connect_to(up);
        if (bfd < 0) {
            fprintf(stderr, "connect @%s failed: %s\n", up, strerror(errno));
            close(dfd);
            continue;
        }
        struct pair *p = malloc(sizeof *p);
        p->daemon_fd = dfd;
        p->b2g_fd = bfd;
        p->idx = idx++;
        fprintf(stderr, "++ pair[%d] daemon->proxy accepted, proxy->b2g connected\n", p->idx);
        fflush(stderr);
        pthread_t t;
        pthread_create(&t, NULL, pair_thread, p);
        pthread_detach(t);
    }
    return 0;
}
