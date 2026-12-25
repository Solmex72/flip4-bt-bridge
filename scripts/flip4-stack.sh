#!/system/bin/sh
# Bring the non-btbridge pieces of the bridge up/down on-device (no PC):
#   flip4-data  (:8113)  — tun + kernel NAT data tunnel
#   flip4-audio (:8112)  — in-call voice (tinyalsa AFE proxy)
#   flip4-inject         — evals flip4-agent.js into the System chrome (Control :8111)
# All idempotent. The watchdog calls `start` before each btbridge (re)launch and
# `stop` when the run-flag clears, so lifecycle follows btctl /on,/off.
TMP=/data/local/tmp
up() {  # name  cmd...
  n=$1; shift
  if pgrep -x "$n" >/dev/null 2>&1; then return; fi
  setsid "$@" >>"$TMP/$n.log" 2>&1 &
  echo "$(date) started $n" >> "$TMP/flip4-stack.log"
}
case "$1" in
  start)
    up flip4-data  "$TMP/flip4-data"  rmnet_data1 8113
    up flip4-audio "$TMP/flip4-audio" 39 16 48000 2 8112 1   # PAL: cap=dev39(downlink) play=dev16(uplink) rate=48000 dir=2 port=8112 UPLINK=1 (two-way).
    # agent injector: verify-first + self-retrying; skip if one is already running
    if ! pgrep -x flip4-inject >/dev/null 2>&1; then
      setsid "$TMP/flip4-inject" "$TMP/flip4-agent.js" >>"$TMP/flip4-inject.log" 2>&1 &
    fi
    ;;
  stop)
    pkill -x flip4-data   # closing its tun fd deletes flip4tun0 (not IFF_PERSIST)
    pkill -x flip4-audio
    # agent stays resident in b2g chrome (idle, self-healing) for the next /on
    echo "$(date) stopped helpers" >> "$TMP/flip4-stack.log"
    ;;
esac
