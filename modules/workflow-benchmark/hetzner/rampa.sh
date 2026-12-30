#!/bin/bash
# rampa.sh <label> <shard ids> <first rate> : finds the highest sustained rate in 8 % steps (1 min each), then holds it
# 10 min (or 92, 85, 78, 70 % of it), and checks that nothing was lost. Results in res/<label>.jsonl; CPU of every server in res/<label>.cpu
source "$(dirname "$0")/lib.sh"; L=$1; ids=$2; r=$3; out=res/$L.jsonl; : > $out; : > res/$L.cpu
cpu(){ for n in $(names); do echo "$n $(on $n "awk '/^cpu /{print \$2+\$3+\$4+\$7+\$8+\$9,\$5,\$6}' /proc/stat")" & done; wait; }
one(){ cpu > .a-$L; line=$(on load "python3 /root/mide.py $ids $1 $2 $3" 2> res/$L.err | tail -1); cpu > .b-$L; [[ $line == {* ]] || { echo "$L rate=$1: measurement failed"; tail -5 res/$L.err; exit 1; }
  echo "$line" | tee -a $out; join <(sort .a-$L) <(sort .b-$L) | awk -v r=$1 '{b=$5-$2;i=$6-$3;w=$7-$4;t=b+i+w; if(t>0)printf "rate=%s %s busy=%.0f%% iowait=%.0f%%\n",r,$1,100*b/t,100*w/t}' >> res/$L.cpu; }
one $r 1 $L-calienta >/dev/null; : > $out; best=0; bad=0
ok(){ tail -1 $out | grep -q '"sustained": true'; }
# 8 % steps from the first rate: up while it is sustained, or down until it is. Every point of a curve gets the same resolution
one $r 1 $L-r$r
if ok; then while best=$r; r=$((r*108/100)); one $r 1 $L-r$r; ok; do :; done
else while r=$((r*92/100)); one $r 1 $L-r$r; ! ok; do [ $r -lt 20 ] && { echo "$L: nothing is sustained"; exit 1; }; done; best=$r; fi
held=0; for pc in 100 92 85 78 70; do h=$((best*pc/100)); one $h 10 $L-h$h; ok && { held=$h; break; }; done; echo "HELD $L $held"; echo $held > res/$L.held
on load "docker run --rm --network host -v /root/bench.jar:/app.jar:ro eclipse-temurin:21-jre java -Dbench.role=verify -Dbench.shards=$ids -Dbench.soak.prefix=$L-h$h -Dbench.jdbc.url='jdbc:postgresql://pg-{shard}:5432/eventconductor' -Dbench.fleet.jdbc.url=jdbc:postgresql://fleet:5432/eventconductor_fleet -jar /app.jar" > res/$L.verify; echo "verify $L rc=$?"
