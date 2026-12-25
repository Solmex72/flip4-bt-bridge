/*
 * flip4-inject — on-device agent injector. Replaces the host RDP path
 * (adb forward tcp:6000 + inject.py), so no PC is needed.
 *
 * Connects straight to the Gecko remote-debugging UNIX socket
 * (/data/local/firefox-debugger-socket), does the modern watcher handshake
 *   getProcess(0) -> processDescriptor.actor -> getTarget -> process.consoleActor
 * then evaluateJSAsync(<flip4-agent.js>) in the certified System chrome, and
 * verifies window.__flip4 came up. Retries while b2g's socket is not yet ready
 * (so it is safe to run at boot).
 *
 * Wire protocol: ASCII "<len>:<json>" packets.
 *
 * Build: armv7a-linux-androideabi21-clang -O2 -o flip4-inject flip4-inject.c
 * Run:   flip4-inject [/data/local/tmp/flip4-agent.js] [socket_path]
 */
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <fcntl.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <sys/stat.h>

#define SOCK_DEFAULT "/data/local/firefox-debugger-socket"
#define AGENT_DEFAULT "/data/local/tmp/flip4-agent.js"

static int g_fd = -1;
static char g_buf[512*1024];
static int g_used = 0;

static int connect_sock(const char *path) {
    int fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd < 0) return -1;
    struct sockaddr_un a; memset(&a, 0, sizeof a);
    a.sun_family = AF_UNIX;
    strncpy(a.sun_path, path, sizeof(a.sun_path) - 1);
    if (connect(fd, (struct sockaddr *)&a, sizeof a) < 0) { close(fd); return -1; }
    return fd;
}

/* Read one "<len>:<json>" packet into out (cap). Returns length, or -1. */
static int read_packet(char *out, int cap) {
    for (;;) {
        char *colon = memchr(g_buf, ':', g_used);
        if (colon) {
            int hl = (int)(colon - g_buf);
            int n = atoi(g_buf);                 /* digits before ':' */
            if (n < 0 || n >= cap) return -1;
            int need = hl + 1 + n;
            if (g_used >= need) {
                memcpy(out, colon + 1, n); out[n] = '\0';
                memmove(g_buf, g_buf + need, g_used - need);
                g_used -= need;
                return n;
            }
        }
        if (g_used >= (int)sizeof(g_buf)) return -1;
        int r = (int)read(g_fd, g_buf + g_used, sizeof(g_buf) - g_used);
        if (r <= 0) return -1;
        g_used += r;
    }
}

static int send_packet(const char *json) {
    char hdr[24];
    int jl = (int)strlen(json);
    int hl = snprintf(hdr, sizeof hdr, "%d:", jl);
    if (write(g_fd, hdr, hl) != hl) return -1;
    int o = 0; while (o < jl) { int w = (int)write(g_fd, json + o, jl - o); if (w <= 0) return -1; o += w; }
    return 0;
}

/* Read packets until one contains needle (or giving up after `tries`). */
static int read_until(const char *needle, char *out, int cap, int tries) {
    for (int i = 0; i < tries; i++) {
        int n = read_packet(out, cap);
        if (n < 0) return -1;
        if (strstr(out, needle)) return n;
    }
    return -1;
}

/* Extract the string value of "key":"..." starting at/after `from`. */
static int extract_str(const char *json, const char *from, const char *key, char *out, int cap) {
    const char *p = from ? strstr(json, from) : json;
    if (!p) return -1;
    char pat[64]; snprintf(pat, sizeof pat, "\"%s\":\"", key);
    p = strstr(p, pat);
    if (!p) return -1;
    p += strlen(pat);
    int i = 0;
    while (*p && *p != '"' && i < cap - 1) out[i++] = *p++;
    out[i] = '\0';
    return i;
}

/* JSON-escape src into out (cap). Returns 0 on success. */
static int json_escape(const char *src, int slen, char *out, int cap) {
    int o = 0;
    for (int i = 0; i < slen; i++) {
        unsigned char c = src[i];
        const char *rep = NULL; char tmp[8];
        switch (c) {
            case '"':  rep = "\\\""; break;
            case '\\': rep = "\\\\"; break;
            case '\n': rep = "\\n"; break;
            case '\r': rep = "\\r"; break;
            case '\t': rep = "\\t"; break;
            case '\b': rep = "\\b"; break;
            case '\f': rep = "\\f"; break;
            default:
                if (c < 0x20) { snprintf(tmp, sizeof tmp, "\\u%04x", c); rep = tmp; }
        }
        if (rep) { int l = (int)strlen(rep); if (o + l >= cap) return -1; memcpy(out + o, rep, l); o += l; }
        else { if (o + 1 >= cap) return -1; out[o++] = c; }
    }
    out[o] = '\0';
    return 0;
}

static char *read_file(const char *path, int *len) {
    int fd = open(path, O_RDONLY);
    if (fd < 0) return NULL;
    struct stat st; fstat(fd, &st);
    char *b = malloc(st.st_size + 1);
    int o = 0; while (o < st.st_size) { int r = (int)read(fd, b + o, st.st_size - o); if (r <= 0) break; o += r; }
    close(fd); b[o] = '\0'; *len = o;
    return b;
}

/* One full inject attempt. Returns 0 if window.__flip4 verified. */
static int inject_once(const char *sockpath, const char *escaped) {
    g_fd = connect_sock(sockpath);
    if (g_fd < 0) return -1;
    g_used = 0;
    static char pkt[512*1024];

    if (read_packet(pkt, sizeof pkt) < 0) { close(g_fd); return -1; }   /* greeting */

    send_packet("{\"to\":\"root\",\"type\":\"getProcess\",\"id\":0}");
    if (read_until("processDescriptor", pkt, sizeof pkt, 20) < 0) { close(g_fd); return -1; }
    char pd[256];
    if (extract_str(pkt, "processDescriptor", "actor", pd, sizeof pd) < 0) { close(g_fd); return -1; }

    char msg[512];
    snprintf(msg, sizeof msg, "{\"to\":\"%s\",\"type\":\"getTarget\"}", pd);
    send_packet(msg);
    if (read_until("consoleActor", pkt, sizeof pkt, 20) < 0) { close(g_fd); return -1; }
    char console[256];
    if (extract_str(pkt, NULL, "consoleActor", console, sizeof console) < 0) { close(g_fd); return -1; }
    fprintf(stderr, "[inject] console=%s\n", console);

    /* verify-first: if the agent is already resident, don't re-eval (idempotent,
     * so the watchdog can call us cheaply on every relaunch). FLIP4_FORCE=1 skips
     * this so a code update reloads: the agent's own guard (window.__flip4.stop())
     * tears down the prior instance on re-eval. */
    if (!getenv("FLIP4_FORCE")) {
        snprintf(msg, sizeof msg, "{\"to\":\"%s\",\"type\":\"evaluateJSAsync\","
            "\"text\":\"(function(){return !!window.__flip4})()\"}", console);
        send_packet(msg);
        if (read_until("evaluationResult", pkt, sizeof pkt, 40) >= 0 && strstr(pkt, "\"result\":true")) {
            close(g_fd); g_fd = -1;
            fprintf(stderr, "[inject] agent already resident\n");
            return 0;
        }
    }

    /* evaluateJSAsync(agent source) */
    static char evalmsg[512*1024];
    int hl = snprintf(evalmsg, sizeof evalmsg,
        "{\"to\":\"%s\",\"type\":\"evaluateJSAsync\",\"text\":\"", console);
    int el = (int)strlen(escaped);
    if (hl + el + 4 >= (int)sizeof evalmsg) { close(g_fd); return -1; }
    memcpy(evalmsg + hl, escaped, el);
    strcpy(evalmsg + hl + el, "\"}");
    send_packet(evalmsg);
    if (read_until("evaluationResult", pkt, sizeof pkt, 40) >= 0) {
        if (strstr(pkt, "\"exception\"") && !strstr(pkt, "\"exception\":null")) {
            fprintf(stderr, "[inject] agent eval exception: %.300s\n", pkt);
        }
    }

    /* verify window.__flip4 */
    snprintf(msg, sizeof msg, "{\"to\":\"%s\",\"type\":\"evaluateJSAsync\","
        "\"text\":\"(function(){return !!window.__flip4})()\"}", console);
    send_packet(msg);
    int ok = 0;
    if (read_until("evaluationResult", pkt, sizeof pkt, 40) >= 0)
        ok = strstr(pkt, "\"result\":true") != NULL;
    close(g_fd); g_fd = -1;
    fprintf(stderr, "[inject] verify window.__flip4 = %s\n", ok ? "true" : "FALSE");
    return ok ? 0 : -1;
}

int main(int argc, char **argv) {
    const char *agent = argc > 1 ? argv[1] : AGENT_DEFAULT;
    const char *sockpath = argc > 2 ? argv[2] : SOCK_DEFAULT;

    int slen = 0;
    char *src = read_file(agent, &slen);
    if (!src) { fprintf(stderr, "[inject] cannot read %s\n", agent); return 1; }
    char *escaped = malloc(slen * 6 + 64);
    if (json_escape(src, slen, escaped, slen * 6 + 64) < 0) { fprintf(stderr, "[inject] escape overflow\n"); return 1; }

    for (int attempt = 1; attempt <= 30; attempt++) {
        if (inject_once(sockpath, escaped) == 0) { fprintf(stderr, "[inject] OK (attempt %d)\n", attempt); return 0; }
        fprintf(stderr, "[inject] attempt %d failed (socket not ready?), retrying\n", attempt);
        sleep(2);
    }
    fprintf(stderr, "[inject] gave up after 30 attempts\n");
    return 1;
}
