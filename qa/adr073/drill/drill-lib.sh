#!/bin/bash
# Shared helpers of the ADR-073 DevKit drills: members a-d on Yaci DevKit's L1 (fixed public test keys), their
# ports, start and stop. Source after drill-run.sh and qa/harness/common.sh.
HTTP_BASE=${HTTP_BASE:-7600}
N2N_BASE=${N2N_BASE:-13900}
DEVKIT_CONTAINER=${DEVKIT_CONTAINER:-node1-yaci-cli-1}
DEVKIT_STORE=${DEVKIT_STORE:-http://localhost:8080/api/v1}
APIKEY=adr073-drill-key
NODES=(${NODES:-a b c d})
THRESHOLD=${THRESHOLD:-3}
seed() { case $1 in a) echo 01;; b) echo 02;; c) echo 04;; d) echo 05;; esac | awk '{s=""; for(i=0;i<32;i++) s=s $1; print s}'; }
pub() { case $1 in
  a) echo 8a88e3dd7409f195fd52db2d3cba5d72ca6709bf1d94121bf3748801b40f6f5c;;
  b) echo 8139770ea87d175f56a35466c34c7ecccb8d8a91b4ee37a25df60f5b8fc9b394;;
  c) echo ca93ac1705187071d67b83c7ff0efe8108e8ec4530575d7726879333dbdabe7c;;
  d) echo 6e7a1cdd29b0b78fd13af4c5598feff4ef2a97166e3ca6f2e4fbfccd80505bf1;; esac; }
idx() { case $1 in a) echo 0;; b) echo 1;; c) echo 2;; d) echo 3;; esac; }
FPRINT=91ee14091200f1e24659112d640e877e9177779dcc81dd06117f013e9190082b
GENID=c2b9c92a865dfa7c218a1a6e49f1dd88163372e40466009876458c01609d0d70
F=${F:-a}
http() { echo $(( HTTP_BASE + $(idx "$1") )); }
n2n() { echo $(( N2N_BASE + $(idx "$1") )); }
api() { echo "http://localhost:$(http "$1")/api/v1"; }

genesis() {
  mkdir -p "$RUN/genesis"
  for file in shelley byron alonzo conway; do
    [ -f "$RUN/genesis/$file-genesis.json" ] || docker cp \
      "$DEVKIT_CONTAINER:/clusters/nodes/default/node/genesis/$file-genesis.json" "$RUN/genesis/" >/dev/null \
      || { echo "cannot copy DevKit's $file genesis" >&2; exit 2; }
  done
}

member_keys() { local m out=""; for m in "${NODES[@]}"; do out="$out${out:+,}$(pub "$m")"; done; echo "$out"; }

start_member() { # <node> [extra -D args]: a member of CHAIN on DevKit's L1, storage under $RUN/<node>
  local n=$1 peers=() m; shift
  for m in "${NODES[@]}"; do [ "$m" = "$n" ] || peers+=("localhost:$(n2n "$m")"); done
  local args=(-Dquarkus.profile=devnet -Dyano.history.projection.enabled=false
    -Dyano.block-producer.enabled=false -Dyano.dev-mode=false -Dyano.client.enabled=true
    -Dyano.remote.host=localhost -Dyano.remote.port=3001)
  for file in shelley byron alonzo conway; do args+=("-Dyano.genesis.$file-genesis-file=$RUN/genesis/$file-genesis.json"); done
  args+=(-Dyano.app-chain.enabled=true -Dyano.app-chain.chain-id=$CHAIN
    "-Dyano.app-chain.members=$(member_keys)" -Dyano.app-chain.sequencer.proposer=$(pub "$F")
    -Dyano.app-chain.threshold=$THRESHOLD -Dyano.app-chain.block.interval-ms=1000
    -Dyano.app-chain.state.commitment-profile=mpf-blake2b256-v1 -Dyano.app-chain.state.format-fingerprint=$FPRINT
    -Dyano.app-chain.state.genesis-id=$GENID
    -Dyano.app-chain.signing-key=$(seed "$n") "-Dyano.app-chain.peers=$(IFS=,; echo "${peers[*]}")"
    -Dyano.app-chain.storage.path=$RUN/$n/appchain -Dyano.app-chain.api.keys=$APIKEY "$@")
  start_yano "$RUN/$n" "$(http "$n")" "$(n2n "$n")" "$RUN/node-$n.log" "${args[@]}"
  echo "$YANO_PID" > "$RUN/node-$n.pid"
}

stop_member() { # <node>: stop the node this drill started, reap it and drop it from the PID file
  local pid; pid=$(cat "$RUN/node-$1.pid" 2>/dev/null) || return 0
  kill "$pid" 2>/dev/null
  for _ in $(seq 1 20); do kill -0 "$pid" 2>/dev/null || break; sleep 1; done
  kill -9 "$pid" 2>/dev/null
  wait "$pid" 2>/dev/null
  if [ -f "$PIDFILE" ]; then
    grep -v "^$pid " "$PIDFILE" > "$PIDFILE.tmp"; mv "$PIDFILE.tmp" "$PIDFILE"
  fi
  rm -f "$RUN/node-$1.pid"
}

up() { [ -f "$RUN/node-$1.pid" ] && kill -0 "$(cat "$RUN/node-$1.pid")" 2>/dev/null; }
tip() { curl -s --max-time 3 "$(api "$1")/app-chain/tip" | jq -r '.height // empty' 2>/dev/null; }

wait_synced() { # <node>: its L1 tip within 10 slots of DevKit's
  local s d
  for i in $(seq 1 360); do
    s=$(yano_tip "$(http "$1")" | jq -r '.slot // 0' 2>/dev/null)
    d=$(curl -s "$DEVKIT_STORE/blocks/latest" | jq -r '.slot // 0')
    [ "${s:-0}" -gt 0 ] && [ $(( d - s )) -le 10 ] && { log "node $1 L1 synced (slot $s)"; return 0; }
    [ $(( i % 12 )) = 0 ] && log "node $1 L1 syncing: slot ${s:-0} of $d"
    sleep 5
  done
  return 1
}

max_tip() { local best=0 t n; for n in "${NODES[@]}"; do up "$n" || continue; t=$(tip "$n"); [ "${t:-0}" -gt "$best" ] && best=$t; done; echo "$best"; }
