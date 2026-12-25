/*
 * btctl — on-device control daemon for the Flip 4 Bluetooth bridge.
 *
 * A tiny HTTP server on 127.0.0.1:8099 that serves BOTH the control UI (a
 * self-contained page) and a JSON API, so the KaiOS web view talks to it
 * same-origin (no CORS, no special permission). It starts/stops the native
 * bridge (btbridge via its watchdog) and reports live status parsed from the
 * bridge log.
 *
 * Design: the bridge "owns the stack" only while KaiOS Bluetooth is OFF in
 * settings (b2g has released bluetoothd). btctl refuses to start the bridge
 * if it detects b2g still holding the stack, and the UI tells the user to
 * turn phone Bluetooth off first.
 *
 * Build: armv7a-linux-androideabi21-clang -O2 -o btctl btctl.c
 * Run:   setsid /data/local/tmp/btctl >/data/local/tmp/btctl.log 2>&1 &
 */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <netinet/in.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <sys/socket.h>
#include <sys/time.h>

#define PORT 8099
#define LOG  "/data/local/tmp/btbridge.log"
#define WD    "/data/local/tmp/wd.sh"
#define FLAG  "/data/local/tmp/bridge.run"
#define WDPID "/data/local/tmp/wd.pid"
#define PAIRFLAG "/data/local/tmp/flip4-ble-pair"   /* btbridge accepts BLE pairing while this is < 120 s old */

/* Run a shell command, capture up to cap-1 bytes of stdout (trimmed). */
static void sh(const char *cmd, char *out, int cap) {
    out[0] = '\0';
    FILE *f = popen(cmd, "r");
    if (!f) return;
    int n = (int)fread(out, 1, cap - 1, f);
    pclose(f);
    while (n > 0 && (out[n-1] == '\n' || out[n-1] == '\r' || out[n-1] == ' ')) n--;
    out[n] = '\0';
}

/* Build the status JSON into buf.
 *  bridge   = the run-flag is set (btctl's intent: the bridge should be up)
 *  adapter  = flag set AND btbridge process actually up (radio owned by us)
 *  clients  = RFCOMM channels currently connected (0 unless adapter up)
 *  contention = flag not set but a bluetoothd exists => phone BT owns the stack */
static void status_json(char *buf, int cap) {
    char flag[8], btd[8], bb[8], clients[16] = "0";
    sh("[ -f " FLAG " ] && echo 1 || echo 0", flag, sizeof(flag));
    sh("pgrep -x bluetoothd >/dev/null && echo 1 || echo 0", btd, sizeof(btd));
    sh("pgrep -x btbridge >/dev/null && echo 1 || echo 0", bb, sizeof(bb));

    int run = atoi(flag);
    int adapter_on = run && atoi(bb);
    int contention = (!run && atoi(btd)) ? 1 : 0;

    if (adapter_on) {
        /* channels up = btbridge's ESTABLISHED splice sockets to the 3 handler
         * loopback ports (8111/8112/8113 = 0x1FAF/1FB0/1FB1). btbridge is the
         * connector, so each live channel is exactly one entry whose rem-port is a
         * handler port. Exact by construction: a silently-torn channel's socket is
         * gone. (The old log tally only ever climbed — its decrement matched "client
         * fd closed", a string btbridge never logs; it writes "client/agent closed".) */
        sh("cat /proc/net/tcp /proc/net/tcp6 2>/dev/null | "
           "awk '$4==\"01\" && $2 ~ /^0100007F/ && $3 ~ /:(1FAF|1FB0|1FB1)$/{n++} END{print n+0}'",
           clients, sizeof(clients));
        if (!clients[0]) strcpy(clients, "0");
    }
    /* hotspot = the gecko SoftAP vdev (wlan2) is up. It lives independently of the
     * BT bridge, so report it separately. */
    /* iPhone = btbridge's BLE control splice, which connects from 127.0.0.2 */
    char ble[8] = "0", pl[16];
    if (adapter_on)
        sh("cat /proc/net/tcp 2>/dev/null | awk '$4==\"01\" && $2 ~ /^0200007F/ && $3 ~ /:1FAF$/{n++} END{print n+0}'",
           ble, sizeof(ble));
    sh("f=" PAIRFLAG "; [ -f $f ] && echo $(( 120 - ($(date +%s) - $(stat -c %Y $f)) )) || echo 0", pl, sizeof(pl));
    int pair_left = atoi(pl) > 0 ? atoi(pl) : 0;
    char wl[8];
    sh("ip -o link show wlan2 2>/dev/null | grep -q 'state UP' && echo 1 || echo 0", wl, sizeof(wl));
    snprintf(buf, cap,
        "{\"bridge\":%d,\"adapter\":%d,\"clients\":%s,\"contention\":%d,\"wifi\":%d,\"ble\":%d,\"pair\":%d}",
        run, adapter_on, clients, contention, atoi(wl), atoi(ble) > 0, pair_left);
}

static void reply(int c, const char *status, const char *ctype, const char *body) {
    char hdr[256];
    int blen = (int)strlen(body);
    int n = snprintf(hdr, sizeof(hdr),
        "HTTP/1.1 %s\r\nContent-Type: %s\r\nContent-Length: %d\r\n"
        "Cache-Control: no-store\r\nConnection: close\r\n\r\n", status, ctype, blen);
    write(c, hdr, n);
    write(c, body, blen);
}

#define WIFICONF "/data/local/tmp/flip4-wifi.conf"
#define INJECT   "/data/local/tmp/flip4-inject"

/* Fire a window.__flip4 method on the resident agent via the RDP injector — the
 * same path the web app/CLI use to toggle the hotspot. Backgrounded: the inject
 * round-trip can take a moment and must not block this single-threaded server.
 * FORCE skips the inject-verify (we call a method, we don't re-inject the agent). */
static void agent_call(const char *js) {
    FILE *f = fopen("/data/local/tmp/.hs.js", "w");
    if (!f) return;
    fputs(js, f);
    fclose(f);
    system("FLIP4_FORCE=1 " INJECT " /data/local/tmp/.hs.js >/dev/null 2>&1 &");
}

/* Read current hotspot ssid/key (defaults if the conf is absent). */
static void read_wifi(char *ssid, int sn, char *key, int kn) {
    snprintf(ssid, sn, "%s", "Flip4-Bridge");
    snprintf(key, kn, "%s", "flip4data");
    FILE *f = fopen(WIFICONF, "r");
    if (!f) return;
    char line[160];
    while (fgets(line, sizeof line, f)) {
        char *nl = strpbrk(line, "\r\n"); if (nl) *nl = '\0';
        if (!strncmp(line, "ssid=", 5)) snprintf(ssid, sn, "%s", line + 5);
        else if (!strncmp(line, "key=", 4)) snprintf(key, kn, "%s", line + 4);
    }
    fclose(f);
}

/* URL-decode in place. */
static void urldec(char *s) {
    char *o = s;
    for (char *p = s; *p; p++) {
        if (*p == '%' && p[1] && p[2]) { int h = 0; sscanf(p + 1, "%2x", &h); *o++ = (char)h; p += 2; }
        else if (*p == '+') *o++ = ' ';
        else *o++ = *p;
    }
    *o = '\0';
}

/* Drop control chars (incl. CR/LF) so a value can't inject extra conf lines. */
static void sanitize(char *s) {
    char *o = s;
    for (char *p = s; *p; p++) if ((unsigned char)*p >= 0x20) *o++ = *p;
    *o = '\0';
}

/* Extract a urlencoded form field from body into out (decoded + sanitized). */
static int form_get(const char *body, const char *field, char *out, int cap) {
    char pat[32]; snprintf(pat, sizeof pat, "%s=", field);
    const char *p = strstr(body, pat);
    if (!p) { out[0] = '\0'; return 0; }
    p += strlen(pat);
    int i = 0; while (*p && *p != '&' && i < cap - 1) out[i++] = *p++;
    out[i] = '\0'; urldec(out); sanitize(out);
    return 1;
}

/* The control UI: self-contained, polls /status, posts /on and /off. */
static const char *PAGE =
"<!DOCTYPE html><html><head><meta charset=utf-8>"
"<meta name=viewport content=\"width=device-width,initial-scale=1\">"
"<title>Flip4 Bridge</title><style>"
"*{box-sizing:border-box}body{margin:0;font-family:sans-serif;background:#111;color:#eee;text-align:center}"
"h1{font-size:18px;padding:10px 0;margin:0;background:#1b1b1b;border-bottom:1px solid #333}"
".big{font-size:15px;width:92%;margin:14px auto;padding:16px;border:0;border-radius:10px;color:#fff}"
".on{background:#1f8a4c}.off{background:#b23b3b}.dim{background:#444}"
".row{display:flex;justify-content:space-between;width:92%;margin:8px auto;padding:9px 12px;background:#1b1b1b;border-radius:8px;font-size:14px}"
".dot{width:12px;height:12px;border-radius:50%;display:inline-block;vertical-align:middle;margin-left:6px}"
".g{background:#2ecc71}.r{background:#e74c3c}.y{background:#f1c40f}"
"#warn{display:none;width:92%;margin:10px auto;padding:10px;background:#5a3a00;border-radius:8px;font-size:13px}"
"small{color:#888;font-size:12px}"
"</style></head><body>"
"<h1>Flip&nbsp;4 Bluetooth Bridge</h1>"
"<div id=warn>Turn OFF phone Bluetooth in Settings first &mdash; the bridge needs the radio to itself.</div>"
"<button id=toggle class=\"big dim\">&hellip;</button>"
"<div class=row><span>Bridge daemon</span><span id=d_bridge class=\"dot y\"></span></div>"
"<div class=row><span>Adapter radio</span><span id=d_adapter class=\"dot y\"></span></div>"
"<div class=row><span>S26+ channels</span><span id=d_clients>&ndash;</span></div>"
"<div class=row><span>iPhone (BLE)</span><span id=d_ble>&ndash;</span></div>"
"<button id=pair class=\"big dim\">Pair iPhone</button>"
"<p><small id=st>connecting&hellip;</small></p>"
"<div class=row style=\"flex-direction:column;align-items:stretch;text-align:left\">"
"<div style=\"margin-bottom:4px\">Wi-Fi hotspot <small>(S26+, iPhone, laptop)</small></div>"
"<button id=wtoggle class=\"big dim\" style=\"margin:4px 0;padding:11px;width:auto\">&hellip;</button>"
"<input id=ssid placeholder=\"network name\" style=\"margin:3px 0;padding:8px;border-radius:6px;border:0;font-size:14px\">"
"<input id=key placeholder=\"password (8-63 chars)\" style=\"margin:3px 0;padding:8px;border-radius:6px;border:0;font-size:14px\">"
"<button id=wsave class=\"big dim\" style=\"margin:6px 0 0;padding:10px;width:auto\">Save Wi-Fi</button>"
"</div>"
"<script>"
"var S={};"
"function set(id,on){document.getElementById(id).className='dot '+(on?'g':'r');}"
"function poll(){fetch('/status').then(function(r){return r.json()}).then(function(j){"
"S=j;set('d_bridge',j.bridge);set('d_adapter',j.adapter);"
"document.getElementById('d_clients').textContent=j.clients+' / 3';"
"var b=document.getElementById('toggle');"
"if(j.bridge){b.textContent='Bridge ON \\u2014 tap to stop';b.className='big on';}"
"else{b.textContent='Bridge OFF \\u2014 tap to start';b.className='big off';}"
"var wt=document.getElementById('wtoggle');"
"if(j.wifi){wt.textContent='Hotspot ON \\u2014 tap to stop';wt.className='big on';}"
"else{wt.textContent='Hotspot OFF \\u2014 tap to start';wt.className='big off';}"
"document.getElementById('d_ble').textContent=j.ble?'connected':'not connected';"
"var pb=document.getElementById('pair');"
"if(j.pair>0){pb.textContent='Pairing open \\u2014 '+j.pair+'s left';pb.className='big on';}"
"else{pb.textContent='Pair iPhone \\u2014 opens for 2 min';pb.className='big dim';}"
"document.getElementById('warn').style.display=j.contention?'block':'none';"
"document.getElementById('st').textContent=j.contention?'phone Bluetooth is holding the radio':"
"(j.bridge?(j.clients+' channel(s) connected'):'idle');"
"}).catch(function(e){document.getElementById('st').textContent='control daemon unreachable';});}"
"document.getElementById('toggle').onclick=function(){"
"var ep=S.bridge?'/off':'/on';var b=this;b.textContent='working\\u2026';b.className='big dim';"
"fetch(ep,{method:'POST'}).then(function(){setTimeout(poll,800);});};"
"document.getElementById('wtoggle').onclick=function(){"
"var ep=S.wifi?'/hotspot/off':'/hotspot/on';var b=this;b.textContent='working\\u2026';b.className='big dim';"
"fetch(ep,{method:'POST'}).then(function(){setTimeout(poll,1500);});};"
"document.getElementById('pair').onclick=function(){"
"this.textContent='opening\\u2026';fetch('/pair',{method:'POST'}).then(function(){setTimeout(poll,300);});};"
"poll();setInterval(poll,2000);"
"fetch('/wifi').then(function(r){return r.json()}).then(function(w){"
"document.getElementById('ssid').value=w.ssid;document.getElementById('key').value=w.key;}).catch(function(){});"
"document.getElementById('wsave').onclick=function(){var b=this;"
"var ss=document.getElementById('ssid').value,kk=document.getElementById('key').value;"
"b.textContent='saving\\u2026';"
"fetch('/wifi',{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},"
"body:'ssid='+encodeURIComponent(ss)+'&key='+encodeURIComponent(kk)})"
".then(function(r){return r.json()}).then(function(j){"
"b.textContent=j.ok?'Saved \\u2014 toggle Hotspot to apply':('Error: '+j.err);"
"setTimeout(function(){b.textContent='Save Wi-Fi';},3000);}).catch(function(){b.textContent='Save failed';});};"
"</script></body></html>";

int main(void) {
    signal(SIGPIPE, SIG_IGN);
    signal(SIGCHLD, SIG_IGN);
    /* CLOEXEC: the bridge children we spawn via system() must NOT inherit the
     * listen socket, or they pin :8099 and btctl can never rebind on restart. */
    int s = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
    int one = 1; setsockopt(s, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    struct sockaddr_in a = {0};
    a.sin_family = AF_INET;
    a.sin_port = htons(PORT);
    a.sin_addr.s_addr = htonl(INADDR_LOOPBACK);  /* 127.0.0.1 only */
    if (bind(s, (struct sockaddr *)&a, sizeof(a)) < 0) { perror("bind"); return 1; }
    listen(s, 8);
    fprintf(stderr, "btctl on 127.0.0.1:%d\n", PORT); fflush(stderr);

    for (;;) {
        /* CLOEXEC on the accepted conn too: a POST /on runs system() while this
         * fd is still open, so without it the client socket also leaks in. */
        int c = accept4(s, NULL, NULL, SOCK_CLOEXEC);
        if (c < 0) continue;
        /* recv timeout: a client that connects but never sends must not wedge
         * this single-threaded server. */
        struct timeval tv = { 2, 0 };
        setsockopt(c, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
        char req[1024];
        int n = (int)read(c, req, sizeof(req) - 1);
        if (n <= 0) { close(c); continue; }
        req[n] = '\0';

        if (!strncmp(req, "GET / ", 6) || !strncmp(req, "GET /index", 10)) {
            reply(c, "200 OK", "text/html; charset=utf-8", PAGE);
        } else if (!strncmp(req, "GET /status", 11)) {
            char j[256]; status_json(j, sizeof(j));
            reply(c, "200 OK", "application/json", j);
        } else if (!strncmp(req, "POST /on", 8)) {
            char j[256]; status_json(j, sizeof(j));
            if (strstr(j, "\"contention\":1")) {
                reply(c, "409 Conflict", "application/json",
                      "{\"ok\":false,\"err\":\"phone Bluetooth is on\"}");
            } else {
                /* set the run-flag, then start the watchdog unless one is already
                 * alive (checked via its PID file, not pgrep -f, to avoid matching
                 * this very shell command). */
                system("touch " FLAG "; "
                       "if [ -f " WDPID " ] && kill -0 \"$(cat " WDPID ")\" 2>/dev/null; "
                       "then :; else setsid sh " WD " 86400 >/dev/null 2>&1 & fi");
                reply(c, "200 OK", "application/json", "{\"ok\":true}");
            }
        } else if (!strncmp(req, "POST /off", 9)) {
            /* clear the flag first (stops the watchdog relaunching), then tear down */
            system("rm -f " FLAG "; pkill -x btbridge; setprop ctl.stop bluetoothd_socket1; "
                   "sleep 1; pkill -x bluetoothd; rm -f " WDPID);
            reply(c, "200 OK", "application/json", "{\"ok\":true}");
        } else if (!strncmp(req, "POST /pair", 10)) {
            /* only opens the window; btbridge still refuses passkey-entry pairing */
            system("touch " PAIRFLAG);
            reply(c, "200 OK", "application/json", "{\"ok\":true}");
        } else if (!strncmp(req, "POST /hotspot/off", 17)) {
            agent_call("(function(){try{window.__flip4.wifiStop();}catch(e){}})();");
            reply(c, "200 OK", "application/json", "{\"ok\":true}");
        } else if (!strncmp(req, "POST /hotspot/on", 16)) {
            agent_call("(function(){try{window.__flip4.wifiStart(true);}catch(e){}})();");
            reply(c, "200 OK", "application/json", "{\"ok\":true}");
        } else if (!strncmp(req, "GET /wifi", 9)) {
            char ssid[64], key[80]; read_wifi(ssid, sizeof ssid, key, sizeof key);
            char j[256]; snprintf(j, sizeof j, "{\"ssid\":\"%s\",\"key\":\"%s\"}", ssid, key);
            reply(c, "200 OK", "application/json", j);
        } else if (!strncmp(req, "POST /wifi", 10)) {
            /* body is tiny (name+password); it arrives in the single read above. */
            char *body = strstr(req, "\r\n\r\n"); body = body ? body + 4 : req + n;
            char ssid[64], key[80];
            form_get(body, "ssid", ssid, sizeof ssid);
            form_get(body, "key", key, sizeof key);
            int sl = (int)strlen(ssid), kl = (int)strlen(key);
            if (sl < 1 || sl > 32 || kl < 8 || kl > 63) {
                reply(c, "400 Bad Request", "application/json",
                      "{\"ok\":false,\"err\":\"name 1-32 and password 8-63 chars\"}");
            } else {
                FILE *wf = fopen(WIFICONF, "w");
                if (wf) { fprintf(wf, "ssid=%s\nkey=%s\n", ssid, key); fclose(wf); }
                reply(c, "200 OK", "application/json",
                      wf ? "{\"ok\":true}" : "{\"ok\":false,\"err\":\"write failed\"}");
            }
        } else {
            reply(c, "404 Not Found", "text/plain", "no");
        }
        close(c);
    }
}
