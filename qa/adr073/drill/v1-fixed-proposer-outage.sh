#!/bin/bash
# ADR-073 V1: a four-member fixed-mode app chain on Yaci DevKit's L1, under continuous load, with the fixed proposer F
# (node a) stopped for an hour. Records blocks per minute before, during and after the outage, the view of every
# height, the hand-back after F returns, and a lagging member restarted during the outage.
#
#   JAR=<extracted yano-x-jvm>/yano.jar RUN=<new empty dir> qa/adr073/drill/v1-fixed-proposer-outage.sh
#
# DevKit must already be running (its container is only read: the genesis files are copied out). The nodes use their
# own ports (HTTP 7600-7603, N2N 13900-13903 by default) and stop only the processes this script started.
set -u
HERE=$(cd "$(dirname "$0")" && pwd)
source "$HERE/drill-run.sh"
source "$HERE/../../harness/common.sh"
CHAIN=${CHAIN:-adr073-v1}
source "$HERE/drill-lib.sh"
HEALTHY_S=${HEALTHY_S:-600}
OUTAGE_S=${OUTAGE_S:-3900}
LAG_AT_S=${LAG_AT_S:-1800}
AFTER_S=${AFTER_S:-600}
HANDBACK_WAIT_S=${HANDBACK_WAIT_S:-1500}
LOAD_INTERVAL_S=${LOAD_INTERVAL_S:-0.2}
K=1024
OUT=$RUN/out
mkdir -p "$OUT"
phase() { echo "$(date +%s) $*" >> "$OUT/phases.txt"; log "PHASE $*"; }

load_loop() { # one message every LOAD_INTERVAL_S to the next live member
  local i=0 n
  while [ -f "$OUT/load.on" ]; do
    n=${NODES[$(( i % 4 ))]}
    if up "$n"; then
      curl -s --max-time 2 -X POST "$(api "$n")/app-chain/messages" -H 'Content-Type: application/json' \
        -H "X-API-Key: $APIKEY" -d "{\"topic\":\"orders\",\"body\":\"m$i\"}" >/dev/null
    fi
    i=$(( i + 1 ))
    sleep "$LOAD_INTERVAL_S"
  done
}

sample_loop() { # every 10 s: each live member's tip, view, leader, sticky leader
  while [ -f "$OUT/load.on" ]; do
    for n in "${NODES[@]}"; do
      up "$n" || continue
      local s; s=$(curl -s --max-time 3 "$(api "$n")/app-chain/status")
      echo "$(date +%s) $n $(tip "$n") $(echo "$s" | jq -c '{v:.sequencer.currentView,l:(.sequencer.leader//"")[0:8],s:(.sequencer.stickyLeader//"")[0:8],hb:.sequencer.nextHandBackHeight,role}' 2>/dev/null)" \
        >> "$OUT/samples.txt"
    done
    sleep 10
  done
}


assert_ports_free $(for n in "${NODES[@]}"; do echo "$(http "$n") $(n2n "$n")"; done) || exit 2
trap 'rm -f "$OUT/load.on"; kill_tracked' EXIT
genesis
for n in "${NODES[@]}"; do start_member "$n"; done
for n in "${NODES[@]}"; do wait_ready "$(http "$n")" 180 || exit 1; done
for n in "${NODES[@]}"; do wait_synced "$n" || exit 1; done
touch "$OUT/load.on"; load_loop & sample_loop &
for _ in $(seq 1 120); do [ "$(max_tip)" -ge 5 ] && break; sleep 5; done
phase "healthy tip=$(max_tip)"; sleep "$HEALTHY_S"

phase "stop-F tip=$(max_tip)"; stop_member "$F"
sleep "$LAG_AT_S"
phase "restart-lagging d stop tip=$(max_tip)"; stop_member d; sleep 30; start_member d
wait_ready "$(http d)" 180; phase "restart-lagging d ready tip=$(max_tip)"
sleep $(( OUTAGE_S - LAG_AT_S - 30 ))

back=$(max_tip); phase "restart-F tip=$back"; start_member "$F"; wait_ready "$(http "$F")" 180
target=$(( (back / K + 1) * K + 20 ))
phase "awaiting hand-back past $target"
for _ in $(seq 1 $(( HANDBACK_WAIT_S / 10 ))); do [ "$(max_tip)" -ge "$target" ] && break; sleep 10; done
if [ "$(max_tip)" -lt "$target" ]; then phase "hand-back wait expired tip=$(max_tip)"; exit 1; fi
phase "after tip=$(max_tip)"; sleep "$AFTER_S"
phase "end tip=$(max_tip)"
rm -f "$OUT/load.on"; sleep 5

last=$(tip b)
for h in $(seq 1 "$last"); do
  curl -s "$(api b)/app-chain/blocks/$h" | jq -r '"\(.height) \(.timestamp) \(.certifiedView) \(.proposer[0:8]) \(.messages | length)"'
done > "$OUT/blocks.txt"
for n in "${NODES[@]}"; do echo "$n $(tip "$n") $(curl -s "$(api "$n")/app-chain/tip" | jq -r .stateRoot)"; done > "$OUT/final-tips.txt"
python3 "$HERE/v1-report.py" "$OUT" "$(pub "$F")" > "$OUT/report.md"
status=$?
cat "$OUT/report.md"
exit "$status"
