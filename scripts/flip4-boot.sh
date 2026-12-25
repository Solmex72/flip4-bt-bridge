#!/system/bin/sh
# Boot autostart hook (Magisk service.d: drop/symlink at /data/adb/service.d/).
# Starts ONLY the control daemon (btctl) so its UI is reachable after a reboot
# with no PC attached. It deliberately does NOT auto-enable the bridge: grabbing
# the radio needs phone Bluetooth OFF first, which btctl's contention guard checks
# when the user taps ON. From there btctl -> watchdog -> flip4-stack brings up the rest.
TMP=/data/local/tmp
# Boot starts OFF: clear any stale run-flag/pid so the :8099 UI reads OFF after a
# restart (btctl's /status "bridge" = flag exists). Bridge is user-initiated via tap ON.
rm -f "$TMP/bridge.run" "$TMP/wd.pid"
sleep 25                         # let /data mount and b2g settle
pgrep -x btctl >/dev/null 2>&1 || setsid "$TMP/btctl" >>"$TMP/btctl.log" 2>&1 &
# Inject the gecko agent at boot (verify-first + self-retrying) so the Wi-Fi
# hotspot toggle works STANDALONE — i.e. for an iPhone/laptop without first
# starting the BT bridge. The agent sits idle-resident (self-healing) until a
# bridge /on needs it; flip4-stack skips re-launching an injector already up.
pgrep -x flip4-inject >/dev/null 2>&1 || setsid "$TMP/flip4-inject" "$TMP/flip4-agent.js" >>"$TMP/flip4-inject.log" 2>&1 &
