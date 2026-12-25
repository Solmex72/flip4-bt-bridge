// flip4-agent.js — runs in the KaiOS System app chrome (chrome://b2g/content/shell.html).
// Injected via the Gecko remote-debugging socket. Opens a loopback TCP server that
// btbridge splices the RFCOMM Control channel to, speaks the PacketFrame wire protocol
// (0xF4 0x4B framing, see shared/.../PacketFrame.java), and services SMS + call signaling
// through navigator.b2g.*  (mobileMessageManager / telephony / mobileConnections[0]).
//
// Idempotent: re-running replaces any prior instance. State lives on window.__flip4.
(function () {
  "use strict";
  try { if (window.__flip4 && window.__flip4.stop) window.__flip4.stop(); } catch (e) {}

  var Cc = Components.classes, Ci = Components.interfaces;
  var b2g = navigator.b2g;
  var mm = b2g.mobileMessageManager;
  var tel = b2g.telephony;
  // Dual-SIM: pick the connection that actually has a registered ICC (the SIM may
  // be in slot 1). Resolved live each call so a SIM swap is picked up.
  function activeConn() {
    var l = b2g.mobileConnections;
    for (var i = 0; i < l.length; i++) { try { if (l[i].iccId) return l[i]; } catch (e) {} }
    return l[0];
  }

  var PORT = 8111;
  var MAGIC0 = 0xF4, MAGIC1 = 0x4B, VER = 1;
  var T = {
    HELLO: 0x01, HELLO_ACK: 0x02, PING: 0x03, PONG: 0x04,
    STATUS_REQ: 0x10, STATUS_RESP: 0x11,
    SMS_SYNC_REQ: 0x20, SMS_SYNC_RESP: 0x21, SMS_SEND: 0x22,
    SMS_SEND_RESULT: 0x23, SMS_INCOMING: 0x24, SMS_MARK_READ: 0x25,
    CONTACTS_SYNC_REQ: 0x30, CONTACTS_SYNC_RESP: 0x31,
    CALL_LOG_SYNC_REQ: 0x32, CALL_LOG_SYNC_RESP: 0x33,
    CALL_DIAL: 0x40, CALL_ANSWER: 0x41, CALL_HANGUP: 0x42,
    CALL_DTMF: 0x43, CALL_MUTE: 0x44, CALL_STATE_EVENT: 0x45,
    WIFI_REQUEST: 0x70, WIFI_PROVISION: 0x71, WIFI_TEARDOWN: 0x72
  };

  function log() {
    try { console.log.apply(console, ["[flip4]"].concat([].slice.call(arguments))); } catch (e) {}
  }

  // CRC32 (matches java.util.zip.CRC32)
  var crcTable = (function () {
    var t = [], c;
    for (var n = 0; n < 256; n++) {
      c = n;
      for (var k = 0; k < 8; k++) c = (c & 1) ? (0xEDB88320 ^ (c >>> 1)) : (c >>> 1);
      t[n] = c >>> 0;
    }
    return t;
  })();
  function crc32(bytes, len) {
    var c = 0xFFFFFFFF;
    for (var i = 0; i < len; i++) c = crcTable[(c ^ bytes[i]) & 0xFF] ^ (c >>> 8);
    return (c ^ 0xFFFFFFFF) >>> 0;
  }
  function u32be(n) { return [(n >>> 24) & 0xFF, (n >>> 16) & 0xFF, (n >>> 8) & 0xFF, n & 0xFF]; }
  function utf8bytes(str) {
    var s = unescape(encodeURIComponent(str)), a = new Array(s.length);
    for (var i = 0; i < s.length; i++) a[i] = s.charCodeAt(i) & 0xFF;
    return a;
  }
  function utf8decode(bytes, off, len) {
    var s = "";
    for (var i = 0; i < len; i++) s += String.fromCharCode(bytes[off + i]);
    try { return decodeURIComponent(escape(s)); } catch (e) { return s; }
  }

  // Every connected phone (S26 over RFCOMM, iPhone over BLE) gets every frame.
  // ponytail: replies are broadcast too, not routed to the asker; route by conn if a phone chokes on the other's sync dumps.
  var conns = [];           // [{ write(array), transport }]
  var seq = 1;

  function sendFrame(type, obj) {
    if (!conns.length) return;
    var payload = utf8bytes(JSON.stringify(obj));
    var header = [MAGIC0, MAGIC1, VER, type].concat(u32be(seq++)).concat(u32be(payload.length));
    var frame = header.concat(payload);
    var crc = crc32(frame, frame.length);
    frame = frame.concat(u32be(crc));
    conns.slice().forEach(function (c) {
      try { c.write(frame); } catch (e) { log("write fail", e); dropConn(c); }
    });
  }
  function dropConn(c) {
    var i = conns.indexOf(c);
    if (i < 0) return;
    conns.splice(i, 1);
    try { c.transport.close(0); } catch (e) {}
    log("client closed (" + conns.length + " left)");
    if (!conns.length && !wifiUserHeld) wifiStop();  /* last phone gone = AP down, unless the user is holding the hotspot */
  }

  // ---- PacketFrame parser over the inbound byte buffer -------------------
  function drainFrames(buf) {
    while (true) {
      // resync to magic
      var i = 0;
      while (i + 1 < buf.length && !(buf[i] === MAGIC0 && buf[i + 1] === MAGIC1)) i++;
      if (i > 0) buf = buf.slice(i);
      if (buf.length < 12) return buf;                 // header incomplete
      if (!(buf[0] === MAGIC0 && buf[1] === MAGIC1)) return buf;
      var len = (buf[8] << 24) | (buf[9] << 16) | (buf[10] << 8) | buf[11];
      len = len >>> 0;
      if (len > 0x100000) { buf = buf.slice(2); continue; } // bogus, skip magic
      var total = 12 + len + 4;
      if (buf.length < total) return buf;              // full frame not here yet
      var type = buf[3];
      var payload = buf.slice(12, 12 + len);
      // CRC check (header[0..11]+payload vs trailer)
      var wantCrc = ((buf[12 + len] << 24) | (buf[12 + len + 1] << 16) | (buf[12 + len + 2] << 8) | buf[12 + len + 3]) >>> 0;
      var gotCrc = crc32(buf, 12 + len);
      var rest = buf.slice(total);
      if (gotCrc === wantCrc) {
        var text = utf8decode(payload, 0, payload.length);
        var json = {};
        if (text) { try { json = JSON.parse(text); } catch (e) { json = {}; } }
        try { handle(type, json); } catch (e) { log("handle err", type, e); }
      } else {
        log("crc mismatch type", type);
      }
      buf = rest;
      if (buf.length < 12) return buf;
    }
  }

  // ---- telephony call tracking -------------------------------------------
  var calls = {};        // callId -> b2g TelephonyCall
  var callSeq = 1;

  function mapState(s) {
    switch (s) {
      case "incoming": return "RINGING";
      case "dialing": case "alerting": return "DIALING";
      case "connected": return "ACTIVE";
      case "held": return "ACTIVE";
      case "disconnected": return "DISCONNECTED";
      default: return "IDLE";
    }
  }
  function callNumber(call) {
    return (call.id && call.id.number) || call.number || "";
  }
  function registerCall(callId, call) {
    calls[callId] = call;
    function emit() {
      var st = mapState(call.state);
      sendFrame(T.CALL_STATE_EVENT, { callId: callId, number: callNumber(call), state: st });
      if (st === "DISCONNECTED") { delete calls[callId]; }
      syncCallFlag();
    }
    call.addEventListener("statechange", emit);
    emit();
  }
  // flip4-audio opens the PAL voice taps ONLY while this file exists (a bridged call is
  // connected/held). PAL reads zero-filled buffers instead of failing when no call is up,
  // and the S26's OFFHOOK fires at DIAL time, so flip4-audio can't see call start/end on
  // its own — an open held past call-end squats the voice path and breaks the next call.
  // ponytail: a b2g crash mid-call leaves the file stale until the agent is re-injected
  // (init clears it); add a flip4-audio max-age check if that ever bites.
  var CALL_FLAG = "/data/local/tmp/flip4-call.active";
  var MUTE_FLAG = "/data/local/tmp/flip4-call.muted";
  function fileFlag(path, on) {
    try {
      var f = Cc["@mozilla.org/file/local;1"].createInstance(Ci.nsIFile);
      f.initWithPath(path);
      if (on && !f.exists()) f.create(Ci.nsIFile.NORMAL_FILE_TYPE, 0x1b6);
      else if (!on && f.exists()) f.remove(false);
    } catch (e) { smsDiag("fileFlag err " + path + " " + e); }
  }
  // Call audio goes to the phone that last answered or dialed. btbridge reads this flag:
  // present = iPhone (its BLE splices connect from 127.0.0.2), absent = S26.
  var BLE_AUDIO_FLAG = "/data/local/tmp/flip4-audio.ble";
  var curConn = null;   // the conn whose frames are being handled right now
  function claimAudio() { if (curConn) fileFlag(BLE_AUDIO_FLAG, curConn.ble); }
  function callFlag(on) { fileFlag(CALL_FLAG, on); if (!on) fileFlag(MUTE_FLAG, false); }
  // Speakerphone ON (b2g left speakerEnabled=true, 2026-12-14) routes the call to the
  // loudspeaker chain: the Flip4 blares AND the PAL tap (earpiece RX2 chain) reads silence.
  // A bridged call must be earpiece-routed (flip4-audio then mutes the earpiece amp), so
  // force it off before raising the flag and re-check 1/s in case b2g flips it back.
  var spkTimer = null;
  function speakerOff() {
    try { if (tel.speakerEnabled) { tel.speakerEnabled = false; smsDiag("speaker forced off"); } } catch (e) {}
    try { if (tel.muted) { tel.muted = false; smsDiag("modem mute forced off"); } } catch (e) {}
  }
  function syncCallFlag() {
    var up = false;
    for (var k in calls) { var s = calls[k].state; if (s === "connected" || s === "held") up = true; }
    if (up) { speakerOff(); if (!spkTimer) spkTimer = setInterval(speakerOff, 1000); }
    else if (spkTimer) { clearInterval(spkTimer); spkTimer = null; }
    callFlag(up);
  }
  callFlag(false);   // fresh agent: no bridged call is up
  function findCall(callId) {
    if (calls[callId]) return calls[callId];
    // fall back to the single active/first call
    var list = tel.calls;
    if (list && list.length) return list[0];
    return null;
  }

  // ---- status ------------------------------------------------------------
  function status() {
    var mc = activeConn();
    var v = mc.voice || {}, d = mc.data || {};
    var sig = null;
    try { sig = (v.signalStrength != null) ? v.signalStrength : (mc.signalStrength && mc.signalStrength.level); } catch (e) {}
    return {
      radioState: mc.radioState,
      operator: (v.network && (v.network.longName || v.network.shortName)) || null,
      voiceState: v.state, voiceConnected: !!v.connected,
      dataState: d.state, dataConnected: !!d.connected,
      signal: sig,
      iccPresent: !!mc.iccId
    };
  }

  // ---- SMS ---------------------------------------------------------------
  function smsToJson(m) {
    var ts = m.timestamp;
    var date = (ts && ts.getTime) ? ts.getTime() : (+ts || Date.now());
    var received = (m.delivery === "received");
    return {
      id: m.id,
      address: received ? (m.sender || "") : (m.receiver || ""),
      body: m.body || "",
      date: date,
      type: received ? 1 : 2
    };
  }
  // KaiOS 4.0 WebSMS: getMessages() returns a MobileMessageIterable; .values() is
  // an async iterator whose .next() yields a Promise<{value,done}>. (Not the old
  // DOMCursor — that silently never fired.) Always emit a response, even on error.
  function smsSync(limit) {
    limit = limit > 0 ? limit : 200;
    var out = [];
    var it;
    try { it = mm.getMessages(null, true).values(); }
    catch (e) { log("getMessages", e); sendFrame(T.SMS_SYNC_RESP, { messages: out }); return; }
    function pump() {
      it.next().then(function (r) {
        if (r.done || out.length >= limit) { log("SMS_SYNC_RESP", out.length); sendFrame(T.SMS_SYNC_RESP, { messages: out }); return; }
        try { out.push(smsToJson(r.value)); } catch (e) { log("smsToJson", e); }
        pump();
      }, function (e) { log("sms iter", e); sendFrame(T.SMS_SYNC_RESP, { messages: out }); });
    }
    pump();
  }
  // The SIM is in slot 1 (slot 0 is empty). send() with no serviceId defaults
  // to slot 0 and fails — mirror activeConn()'s slot pick for sends too.
  function activeServiceId() {
    var l = b2g.mobileConnections;
    for (var i = 0; i < l.length; i++) { try { if (l[i].iccId) return i; } catch (e) {} }
    return 0;
  }
  // Append-only diag the host can read (chrome console.log doesn't reach logcat).
  function smsDiag(s) {
    try {
      var f = Cc["@mozilla.org/file/local;1"].createInstance(Ci.nsIFile);
      f.initWithPath("/data/local/tmp/flip4-sms.log");
      var os = Cc["@mozilla.org/network/file-output-stream;1"].createInstance(Ci.nsIFileOutputStream);
      os.init(f, 0x02 | 0x08 | 0x10, 0x1b6, 0);   // WRONLY|CREATE|APPEND
      var bo = Cc["@mozilla.org/binaryoutputstream;1"].createInstance(Ci.nsIBinaryOutputStream);
      bo.setOutputStream(os);
      var line = "[" + Date.now() + "] " + s + "\n", by = [];
      for (var i = 0; i < line.length; i++) by.push(line.charCodeAt(i) & 255);
      bo.writeByteArray(by); bo.flush(); os.close();
    } catch (e) {}
  }
  function smsSend(msg) {
    var rid = msg.requestId;
    var sid = activeServiceId();
    smsDiag("SMS_SEND recv to=" + msg.address + " len=" + ((msg.body || "").length) + " sid=" + sid);
    function ok() { smsDiag("send OK sid=" + sid + " to=" + msg.address); sendFrame(T.SMS_SEND_RESULT, { requestId: rid, success: true }); }
    function fail(err) { smsDiag("send FAIL sid=" + sid + " to=" + msg.address + " err=" + err); sendFrame(T.SMS_SEND_RESULT, { requestId: rid, success: false, error: String(err) }); }
    try {
      var req;
      try { req = mm.send(msg.address, msg.body, { serviceId: sid }); }
      catch (e1) { smsDiag("send(serviceId) threw, retry bare: " + e1); req = mm.send(msg.address, msg.body); }
      if (req && req.length) req = req[0];                 // multi-SIM array
      if (req && typeof req.then === "function") {         // Promise-style
        req.then(ok, function (e) { fail((e && e.name) || e || "send failed"); });
      } else if (req) {                                     // DOMRequest-style
        req.onsuccess = ok;
        req.onerror = function () { fail((req.error && req.error.name) || "send failed"); };
      } else { ok(); }
    } catch (e) { fail(e); }
  }
  function smsMarkRead(msg) {
    // S26 sends {threadId,address}; b2g marks by message id, so mark unread received msgs from that address.
    var addr = msg.address, it;
    try { it = mm.getMessages(null, true).values(); } catch (e) { return; }
    function pump() {
      it.next().then(function (r) {
        if (r.done) return;
        var m = r.value;
        if (m && !m.read && m.delivery === "received" && (!addr || m.sender === addr)) {
          try { mm.markMessageRead(m.id, true); } catch (e) {}
        }
        pump();
      }, function () {});
    }
    pump();
  }
  // Call history lives in the communications app's IndexedDB (DB "calllog",
  // store "calllog_store", index "date"). Flip 4 is the store of record; sync to S26.
  // S26+ owns contacts, so emit raw numbers and let the Samsung resolve names.
  function callLogSync(limit) {
    limit = limit > 0 ? limit : 200;
    var out = [];
    function done() { log("CALL_LOG_SYNC_RESP", out.length); sendFrame(T.CALL_LOG_SYNC_RESP, { calls: out }); }
    try {
      var uri = Services.io.newURI("http://communications.localhost");
      var pr = Services.scriptSecurityManager.createContentPrincipal(uri, {});
      var req = indexedDB.openForPrincipal(pr, "calllog");
      req.onerror = done;
      req.onsuccess = function () {
        var db = req.result;
        try {
          var st = db.transaction("calllog_store", "readonly").objectStore("calllog_store");
          var cur = st.index("date").openCursor(null, "prev"); // newest first
          cur.onsuccess = function () {
            var c = cur.result;
            if (!c || out.length >= limit) { try { db.close(); } catch (e) {} done(); return; }
            var o = c.value || {};
            var type = (o.callType && o.callType.indexOf("missed") >= 0) ? "missed" : (o.direction || "incoming");
            out.push({
              number: o.number || "",
              date: (o.date && o.date.getTime) ? o.date.getTime() : (+o.date || 0),
              type: type,
              duration: o.duration || 0
            });
            c.continue();
          };
          cur.onerror = function () { try { db.close(); } catch (e) {} done(); };
        } catch (e) { try { db.close(); } catch (e2) {} done(); }
      };
    } catch (e) { log("calllog", e); done(); }
  }

  // ---- Wi-Fi fast data path (native SoftAP via framework tethering) ------
  // The TCL/Qualcomm SoftAP lives on a DEDICATED wlan2 vdev that only the platform
  // Wi-Fi HAL can create; raw hostapd on wlan0 associates a STA but never TX's downlink
  // data (the DHCP OFFER), proven 2026-12-11. So bring the AP up through gecko's
  // tetheringManager, which creates wlan2 + runs the framework dnsmasq (DHCP) + NAT to
  // rmnet (cellular). That gives a VISIBLE WPA2 hotspot any device (S26, iPhone, laptop)
  // can join and reach the internet directly — no relay. BT-drop still tears it down
  // (the gate: no BT link, no Wi-Fi). SSID/password come from flip4-wifi.conf (written by
  // the Flip4 Bridge web app), defaults below. Verified end-to-end 2026-12-11: S26 joined,
  // leased 192.168.49.44, ping 8.8.8.8 0% loss. Cc/Ci are root (b2g chrome, uid 0).
  var WIFI_CONF = "/data/local/tmp/flip4-wifi.conf";
  var WIFI_SSID_DEFAULT = "Flip4-Bridge";
  var WIFI_KEY_DEFAULT = "flip4data";                    // >=8 chars; the user changes it in the web app
  var WIFI_SSID = WIFI_SSID_DEFAULT;
  var wifiUp = false;
  var wifiUserHeld = false;                              // menu/control-path turned it on => survive BT drops
  var wifiLastStart = 0;                                 // debounce tethering re-enables
  function readFile(path) {
    try {
      var f = Cc["@mozilla.org/file/local;1"].createInstance(Ci.nsIFile);
      f.initWithPath(path);
      if (!f.exists()) return null;
      var is = Cc["@mozilla.org/network/file-input-stream;1"].createInstance(Ci.nsIFileInputStream);
      is.init(f, -1, -1, 0);
      var sis = Cc["@mozilla.org/scriptableinputstream;1"].createInstance(Ci.nsIScriptableInputStream);
      sis.init(is);
      var s = sis.read(sis.available()); sis.close(); is.close();
      return s;
    } catch (e) { return null; }
  }
  function wifiConf() {                                   // {ssid, key} from conf file, safe defaults
    var ssid = WIFI_SSID_DEFAULT, key = WIFI_KEY_DEFAULT;
    var txt = readFile(WIFI_CONF);
    if (txt) {
      var ms = /^[ \t]*ssid[ \t]*=[ \t]*(.+?)[ \t]*$/mi.exec(txt);
      var mk = /^[ \t]*key[ \t]*=[ \t]*(.+?)[ \t]*$/mi.exec(txt);
      if (ms && ms[1]) ssid = ms[1];
      if (mk && mk[1]) key = mk[1];
    }
    if (key.length < 8 || key.length > 63) {              // WPA2 bound: never bring up a weak/invalid AP
      log("WIFI key invalid (" + key.length + " chars), using default");
      key = WIFI_KEY_DEFAULT;
    }
    WIFI_SSID = ssid;
    return { ssid: ssid, key: key };
  }
  function provision(c) {
    sendFrame(T.WIFI_PROVISION, { ssid: c.ssid, psk: c.key, gw: "192.168.49.1", prefix: 24, relayPort: 8114 });
    log("WIFI provisioned, ssid=" + c.ssid);
  }
  // Re-originate tethered TCP locally so the carrier's TTL-based tether throttle
  // sees native (TTL 64) traffic — this kernel can't rewrite TTL/HL any other way.
  // Rules are keyed to wlan2, which only exists while tethering is up, so they are
  // reinstalled on every bring-up. QUIC (udp/443) is rejected to force TCP, which
  // the proxy accelerates. Binary persists in /data/local/tmp like the rest.
  function ttlProxy() {
    exec(
      "pgrep -x flip4-ttlproxy >/dev/null 2>&1 || setsid /data/local/tmp/flip4-ttlproxy </dev/null >/data/local/tmp/ttlproxy.log 2>&1 & " +
      // The framework finishes (re)building its tether FORWARD/nat rules a few
      // seconds AFTER setTetheringEnabled resolves, which wipes a rule inserted
      // right now (the FORWARD REJECT especially). Reassert idempotently over a
      // ~12s window so the last pass lands after it settles.
      // ponytail: fixed retry window; a later framework rebuild (rare — only on
      // interface/tether state change) is re-covered by the next bring-up.
      "setsid sh -c 'for i in 1 2 3 4; do " +
      "iptables -t nat -D PREROUTING -i wlan2 -p tcp ! -d 192.168.49.0/24 -j REDIRECT --to-ports 8120 2>/dev/null; " +
      "iptables -t nat -A PREROUTING -i wlan2 -p tcp ! -d 192.168.49.0/24 -j REDIRECT --to-ports 8120; " +
      "iptables -D FORWARD -i wlan2 -p udp --dport 443 -j REJECT 2>/dev/null; " +
      "iptables -I FORWARD 1 -i wlan2 -p udp --dport 443 -j REJECT; " +
      "sleep 3; done' </dev/null >/dev/null 2>&1 &");
  }
  function wifiStart(userHeld) {
    // userHeld = someone tapped the menu/web toggle (vs the S26's WIFI_REQUEST).
    // A held hotspot is standalone (iPhone/laptop) and is NOT torn down when the
    // S26's BT link drops; a request-driven one still follows the BT gate.
    if (userHeld) wifiUserHeld = true;
    var c = wifiConf();
    var now = Date.now();
    // tetheringManager owns the wlan2 lifecycle; re-enabling a live AP is cheap, but
    // debounce rapid repeats so we don't bounce a client that is mid-associate.
    if (now - wifiLastStart > 3000) {
      wifiLastStart = now;
      try {
        var cfg = {
          ssid: c.ssid, security: "wpa2-psk", key: c.key,
          ip: "192.168.49.1", prefix: 24,
          startIp: "192.168.49.10", endIp: "192.168.49.50",
          dns1: "8.8.8.8", dns2: "8.8.4.4",
          channel: 6, hidden: false, maxNumSta: 10
        };
        b2g.tetheringManager.setTetheringEnabled(true, "wifi", cfg).then(
          function () { log("WIFI tethering up, ssid=" + c.ssid); ttlProxy(); },
          function (e) { log("WIFI tethering enable failed: " + e); });
      } catch (e) { log("WIFI start err: " + e); }
    }
    wifiUp = true;
    provision(c);
  }
  function wifiStop() {
    if (!wifiUp) return;
    wifiUp = false;
    wifiUserHeld = false;                                // an explicit stop (menu OFF / teardown) clears the hold
    wifiLastStart = 0;
    try {
      b2g.tetheringManager.setTetheringEnabled(false, "wifi").then(
        function () { log("WIFI tethering down"); },
        function (e) { log("WIFI tethering disable failed: " + e); });
    } catch (e) { log("WIFI stop err: " + e); }
  }

  // ---- dispatch ----------------------------------------------------------
  function handle(type, m) {
    try { smsDiag("RX type=0x" + type.toString(16) + (m && m.number ? " number=" + m.number : "") + (m && m.callId ? " callId=" + m.callId : "")); } catch (e) {}
    switch (type) {
      case T.HELLO: log("HELLO", m); sendFrame(T.HELLO_ACK, status()); break;
      case T.PING: sendFrame(T.PONG, {}); break;
      case T.STATUS_REQ: sendFrame(T.STATUS_RESP, status()); break;
      case T.SMS_SYNC_REQ: smsSync(m.limit || 200); break;
      case T.SMS_SEND: smsSend(m); break;
      case T.SMS_MARK_READ: smsMarkRead(m); break;
      case T.CALL_LOG_SYNC_REQ: callLogSync(m.limit || 200); break;
      case T.CONTACTS_SYNC_REQ: sendFrame(T.CONTACTS_SYNC_RESP, { contacts: [] }); break; // S26+ owns contacts
      case T.CALL_DIAL:
        claimAudio();
        (function () {
          var cid = m.callId || ("out-" + (callSeq++));
          var sid = activeServiceId();   // dial on the registered SIM (slot 1), not empty slot 0
          smsDiag("CALL_DIAL recv to=" + m.number + " sid=" + sid);
          function drop(why) {
            smsDiag("CALL_DIAL FAIL sid=" + sid + " to=" + m.number + " err=" + why);
            sendFrame(T.CALL_STATE_EVENT, { callId: cid, number: m.number, state: "DISCONNECTED", error: String(why) });
          }
          try {
            // KaiOS WebTelephony dial(number, type, isRtt, serviceId): serviceId is the
            // 4TH arg, not the 2nd (stock dialer voice path = dial(num, type, false, sid)).
            // type is ignored for a CS voice call in TelephonyService.jsm; 0 = voice.
            // Was dial(num, sid, false, false) -> serviceId defaulted to 0 (empty slot 0)
            // -> NoSubscription/ServiceNotAvailable. Put sid (slot 1) in the 4th position.
            var p = tel.dial(m.number, 0, false, sid);
            Promise.resolve(p).then(function (call) {
              if (call) { smsDiag("CALL_DIAL ok sid=" + sid + " to=" + m.number); registerCall(cid, call); }
              else drop("no call object");
            }, function (err) {
              log("dial err", err);
              drop((err && err.name) || err || "dial rejected");
            });
          } catch (e) {
            drop(e);
          }
        })();
        break;
      case T.CALL_ANSWER: {
        // KaiOS TelephonyCall.answer REQUIRES 1 arg (call type) on this build — bare answer()
        // throws "At least 1 argument required". 0 = voice, same convention as the dial() path.
        // ACTIVE is emitted by registerCall's statechange listener once the call connects.
        var c = findCall(m.callId);
        if (c) {
          claimAudio();
          try {
            Promise.resolve(c.answer(0)).then(null,
              function (err) { smsDiag("CALL_ANSWER reject id=" + m.callId + " " + ((err && err.name) || err) + " " + (err && err.message)); });
          } catch (e) { smsDiag("CALL_ANSWER throw id=" + m.callId + " " + e); }
        } else { smsDiag("CALL_ANSWER no-call id=" + m.callId); }
      } break;
      case T.CALL_HANGUP: {
        var c2 = findCall(m.callId);
        if (c2) { try { c2.hangUp(); } catch (e) { log("hangup", e); } }
        else { try { tel.hangUpAllCalls(); } catch (e) {} }
      } break;
      case T.CALL_DTMF:
        try { tel.startTone(m.digit); setTimeout(function () { try { tel.stopTone(); } catch (e) {} }, 180); } catch (e) {}
        break;
      // S26 mute = stop injecting the S26 mic (flip4-audio skips VOICE_CALL_MUSIC writes
      // while MUTE_FLAG exists). NOT tel.muted: that mutes the modem TX, which also kills
      // the injected S26 uplink — far end heard nothing (2026-12-14).
      case T.CALL_MUTE: smsDiag("CALL_MUTE muted=" + m.muted); fileFlag(MUTE_FLAG, !!m.muted); break;
      case T.WIFI_REQUEST: wifiStart(); break;          // sta_mac ignored (randomized, not a gate)
      case T.WIFI_TEARDOWN: wifiStop(); break;          // cooperative drop if S26 asks
      default: log("unhandled type", type);
    }
  }

  // ---- event listeners (persist across client reconnects) ----------------
  mm.onreceived = function (e) { try { sendFrame(T.SMS_INCOMING, smsToJson(e.message)); } catch (ex) { log("onreceived", ex); } };
  tel.onincoming = function (e) {
    var call = e.call, cid = "in-" + (callSeq++);
    registerCall(cid, call);
  };

  // ---- loopback TCP server ----------------------------------------------
  var tm = Cc["@mozilla.org/thread-manager;1"].getService().currentThread;
  var serverSocket = Cc["@mozilla.org/network/server-socket;1"].createInstance(Ci.nsIServerSocket);
  serverSocket.init(PORT, true /* loopbackOnly */, -1);

  function setupConn(transport) {
    var rawIn = transport.openInputStream(0, 0, 0);
    var rawOut = transport.openOutputStream(Ci.nsITransport.OPEN_BLOCKING, 0, 0);
    var bout = Cc["@mozilla.org/binaryoutputstream;1"].createInstance(Ci.nsIBinaryOutputStream);
    bout.setOutputStream(rawOut);
    var asyncIn = rawIn.QueryInterface(Ci.nsIAsyncInputStream);
    var bin = Cc["@mozilla.org/binaryinputstream;1"].createInstance(Ci.nsIBinaryInputStream);
    bin.setInputStream(asyncIn);
    var buf = [];
    var ble = false;
    try { ble = transport.getScriptablePeerAddr().address === "127.0.0.2"; } catch (e) { log("peer addr", e); }
    var conn = {
      ble: ble,
      transport: transport,
      write: function (arr) {
        try { bout.writeByteArray(arr); } catch (e) { bout.writeByteArray(arr, arr.length); }
        bout.flush();
      }
    };
    conns.push(conn);
    log("client connected (" + (ble ? "iPhone/BLE" : "S26/RFCOMM") + ", " + conns.length + " total)");
    var reader = {
      onInputStreamReady: function (stream) {
        var avail;
        try { avail = asyncIn.available(); }
        catch (e) { dropConn(conn); return; }
        if (avail > 0) {
          var chunk = bin.readByteArray(avail);
          buf = buf.concat(chunk);
          curConn = conn;
          try { buf = drainFrames(buf); } finally { curConn = null; }
        }
        asyncIn.asyncWait(reader, 0, 0, tm);
      }
    };
    asyncIn.asyncWait(reader, 0, 0, tm);
  }

  serverSocket.asyncListen({
    onSocketAccepted: function (server, transport) { try { setupConn(transport); } catch (e) { log("accept err", e); } },
    onStopListening: function () { log("server stopped"); }
  });

  // ---- bring up the native control daemon (btctl) as root ----------------
  // b2g chrome runs as root (uid 0), so nsIProcess execs the native binaries
  // directly — no Magisk, no PC. btctl serves the on-device control UI/API on
  // 127.0.0.1:8099 that the Flip4 Bridge app (flip4-ctl-app) talks to.
  // Idempotent: the shell guard skips if btctl is already running.
  function exec(cmd) {
    try {
      var sh = Cc["@mozilla.org/file/local;1"].createInstance(Ci.nsIFile);
      sh.initWithPath("/system/bin/sh");
      var p = Cc["@mozilla.org/process/util;1"].createInstance(Ci.nsIProcess);
      p.init(sh);
      p.run(false, ["-c", cmd], 2);   // async: never block the chrome thread
      return true;
    } catch (e) { log("exec fail", e); return false; }
  }
  try {
    exec("pgrep -x btctl >/dev/null 2>&1 || setsid /data/local/tmp/btctl >>/data/local/tmp/btctl.log 2>&1 &");
    log("btctl ensure-started");
  } catch (e) { log("btctl start err", e); }

  window.__flip4 = {
    exec: exec,   // exposed so the control path can grow without a re-architecture
    wifiStart: wifiStart,   // control path (web app / btctl) can toggle the hotspot directly
    wifiStop: wifiStop,
    stop: function () {
      try { serverSocket.close(); } catch (e) {}
      conns.slice().forEach(function (c) { try { c.transport.close(0); } catch (e) {} });
      try { mm.onreceived = null; } catch (e) {}
      try { tel.onincoming = null; } catch (e) {}
      try { wifiStop(); } catch (e) {}
      callFlag(false);
      conns = [];
    }
  };
  log("agent listening on 127.0.0.1:" + PORT);
  return "flip4-agent up on " + PORT;
})();
