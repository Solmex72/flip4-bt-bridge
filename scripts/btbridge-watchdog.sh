#!/system/bin/sh
# Keep the native bridge listening while the run-flag exists. btctl owns the
# flag: /on creates it, /off removes it. The loop relaunches btbridge if it
# dies (crash or window elapse) but ONLY while the flag is set, so /off is
# deterministic — no independent restart fighting the control app.
#
# btbridge sets scan_mode=CONNECTABLE on every bring-up, so every (re)start is
# connectable; the run-flag gate means we never relaunch into a flapping race.
BIN=/data/local/tmp/btbridge
LOG=/data/local/tmp/btbridge.log
FLAG=/data/local/tmp/bridge.run
PIDF=/data/local/tmp/wd.pid
SOCK=bluetoothd_socket1
WINDOW=${1:-3600}
STACK=/data/local/tmp/flip4-stack.sh
echo $$ > "$PIDF"          # liveness marker for btctl's start guard (no pgrep self-match)
trap 'rm -f "$PIDF"' EXIT
while [ -f "$FLAG" ]; do
  echo "=== $(date) relaunch (window=${WINDOW}s) ===" >> "$LOG"
  sh "$STACK" start       # ensure agent + flip4-data + flip4-audio are up (idempotent)
  "$BIN" "$SOCK" "$WINDOW" >> "$LOG" 2>&1 &
  BPID=$!
  sleep 1
  [ -f "$FLAG" ] && setprop ctl.start "$SOCK"
  wait $BPID
  setprop ctl.stop "$SOCK"
  echo "=== $(date) btbridge exited ===" >> "$LOG"
  [ -f "$FLAG" ] && sleep 2
done
sh "$STACK" stop          # flag cleared: tear down the helpers (agent stays resident)
echo "=== $(date) run-flag cleared, watchdog exiting ===" >> "$LOG"
