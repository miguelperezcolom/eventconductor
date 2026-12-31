#!/bin/bash
# curva.sh [shards...] : one point per number of shards (8 4 2 1 unless told otherwise), each from empty databases. Run it on the load server
cd "$(dirname "$0")"; source ./lib.sh; mkdir -p res; [ $# -gt 0 ] || set -- 8 4 2 1
for k in "$@"; do ids=$(seq -s, 0 $((k-1))); p=""; for i in $(seq 0 $((k-1))); do ./shard.sh $i 48 $ids s-$i:2 > res/s$k-$i.log 2>&1 & p="$p $!"; done
  for x in $p; do wait $x || { echo "s$k: a shard did not start"; exit 1; }; done
  ./rampa.sh s$k $ids $((k*133)) > res/s$k.out 2>&1 || echo "s$k FAILED"; grep -a "HELD\|verify" res/s$k.out; done
