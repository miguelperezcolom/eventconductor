#!/bin/bash
# the whole fleet of curve 2: 21 servers with `load`
cd "$(dirname "$0")"; a="load:ccx33 kafka-0:ccx33 kafka-1:ccx33 kafka-2:ccx33 fleet:ccx23"; for i in 0 1 2 3 4 5 6 7; do a="$a pg-${i}:ccx23 s-${i}:ccx33"; done; ./up.sh $a; echo "rc=$?"
