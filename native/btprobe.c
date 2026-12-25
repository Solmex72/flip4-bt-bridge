/*
 * btprobe — stand in for b2g: listen on the bluetoothd IPC socket and log
 * every PDU the daemon sends, with any SCM_RIGHTS fd count. Does not reply.
 *
 * Used with Bluetooth OFF in settings (so b2g has released the stack):
 *   btprobe bluetoothd_socket1 2>log &
 *   setprop ctl.start bluetoothd_socket1      # daemon connects to us
 * Reveals: whether the bluetoothd SELinux domain may connect to our socket,
 * how many connections it opens, and whether it sends anything before we
 * REGISTER. Groundwork for the real client.
 *
 * Build: armv7a-linux-androideabi21-clang -O2 -o btprobe btprobe.c
 */
#define _GNU_SOURCE
#include <errno.h>
#include <pthread.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#include <sys/socket.h>
#include <sys/un.h>

#define MAXFDS 16
#define BUFSZ  8192

static pthread_mutex_t mx = PTHREAD_MUTEX_INITIALIZER;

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

static void dump(int idx, const unsigned char *b, ssize_t n, int nf) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    pthread_mutex_lock(&mx);
    fprintf(stderr, "%ld.%03ld c%d len=%zd fds=%d:",
            (long)t.tv_sec, t.tv_nsec / 1000000L, idx, n, nf);
    ssize_t lim = n < 128 ? n : 128;
    for (ssize_t i = 0; i < lim; i++) fprintf(stderr, " %02x", b[i]);
    if (n > lim) fprintf(stderr, " ...");
    fputc('\n', stderr);
    pthread_mutex_unlock(&mx);
    fflush(stderr);
}

struct conn { int fd; int idx; };

static void *conn_thread(void *arg) {
    struct conn *c = arg;
    unsigned char buf[BUFSZ];
    char cbuf[CMSG_SPACE(sizeof(int) * MAXFDS)];
    for (;;) {
        struct iovec iov = { buf, sizeof(buf) };
        struct msghdr m = { 0 };
        m.msg_iov = &iov;
        m.msg_iovlen = 1;
        m.msg_control = cbuf;
        m.msg_controllen = sizeof(cbuf);
        ssize_t n = recvmsg(c->fd, &m, 0);
        if (n <= 0) {
            pthread_mutex_lock(&mx);
            fprintf(stderr, "c%d closed (n=%zd %s)\n", c->idx, n, n < 0 ? strerror(errno) : "eof");
            pthread_mutex_unlock(&mx);
            break;
        }
        int nf = 0;
        for (struct cmsghdr *cm = CMSG_FIRSTHDR(&m); cm; cm = CMSG_NXTHDR(&m, cm))
            if (cm->cmsg_level == SOL_SOCKET && cm->cmsg_type == SCM_RIGHTS)
                nf = (int)((cm->cmsg_len - CMSG_LEN(0)) / sizeof(int));
        dump(c->idx, buf, n, nf);
    }
    close(c->fd);
    free(c);
    return NULL;
}

int main(int argc, char **argv) {
    const char *name = argc > 1 ? argv[1] : "bluetoothd_socket1";
    int lf = socket(AF_UNIX, SOCK_SEQPACKET, 0);
    struct sockaddr_un a;
    socklen_t len = abstract_addr(&a, name);
    if (bind(lf, (struct sockaddr *)&a, len) < 0) { perror("bind"); return 1; }
    if (listen(lf, 4) < 0) { perror("listen"); return 1; }
    fprintf(stderr, "btprobe listening @%s\n", name);
    fflush(stderr);
    int i = 0;
    for (;;) {
        int f = accept(lf, NULL, NULL);
        if (f < 0) { if (errno == EINTR) continue; perror("accept"); break; }
        pthread_mutex_lock(&mx);
        fprintf(stderr, "++ accepted c%d\n", i);
        pthread_mutex_unlock(&mx);
        fflush(stderr);
        struct conn *c = malloc(sizeof *c);
        c->fd = f;
        c->idx = i++;
        pthread_t t;
        pthread_create(&t, NULL, conn_thread, c);
        pthread_detach(t);
    }
    return 0;
}
