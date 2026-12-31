#!/bin/bash
# up.sh name:type ... : creates the servers that do not exist yet, only reachable by SSH from this address; private network between them
source "$(dirname "$0")/lib.sh"; set -e
[ -f key ] || ssh-keygen -q -t ed25519 -N '' -C ec-stress -f key
hcloud ssh-key describe ec-stress >/dev/null 2>&1 || hcloud ssh-key create --name ec-stress --public-key-from-file key.pub
hcloud network describe ec-stress >/dev/null 2>&1 || { hcloud network create --name ec-stress --ip-range 10.10.0.0/16; hcloud network add-subnet ec-stress --type cloud --network-zone eu-central --ip-range 10.10.1.0/24; }
me=$(curl -s4 --max-time 10 https://ifconfig.me); [[ $me =~ ^[0-9.]+$ ]] || { echo "own address unknown"; exit 1; }
hcloud firewall describe ec-stress >/dev/null 2>&1 || { hcloud firewall create --name ec-stress; hcloud firewall add-rule ec-stress --direction in --protocol tcp --port 22 --source-ips "$me/32"; }
refresh; pids=""
for s in "$@"; do n=${s%:*}; [ -n "$(ip $n)" ] && continue
  ( for try in 1 2 3 4 5; do hcloud server describe $n >/dev/null 2>&1 && exit 0
    hcloud server create --name $n --type ${s#*:} --image docker-ce --location $LOC --ssh-key ec-stress --network ec-stress --firewall ec-stress --label use=ec-stress --without-ipv6 >/dev/null 2>.err-$n && exit 0; sleep $((5+RANDOM%15)); done; tail -1 .err-$n; exit 1 ) & pids="$pids $!"; done
for p in $pids; do wait $p || { echo "a server was not created"; exit 1; }; done
refresh; awk '{print $3,$1}' servers.txt > hosts.txt
for n in $(names); do grep -qx "$n" ready.txt 2>/dev/null && continue; ssh-keygen -R "$(ip $n)" -f known_hosts >/dev/null 2>&1; ( for i in $(seq 40); do on $n true 2>/dev/null && break; sleep 5; done
  on $n "sed -i '/# ecs/d; /^127.0.1.1/d' /etc/hosts; sed 's/\$/ # ecs/' >> /etc/hosts; docker info >/dev/null" < hosts.txt && echo "$n" >> ready.txt && echo "$n ready" || echo "$n NOT READY" ) & done | tee up.log; wait
! grep -q "NOT READY" up.log || exit 1
# servers that were already prepared only get the lines they lack (append, so a running measurement is not disturbed)
for n in $(names); do on $n 'while read -r a h; do grep -q "^$a $h # ecs" /etc/hosts && continue; grep -q " $h # ecs" /etc/hosts && sed -i "/ $h # ecs/d" /etc/hosts; echo "$a $h # ecs" >> /etc/hosts; done' < hosts.txt & done; wait
[ $(for n in $(names); do on $n 'grep "# ecs" /etc/hosts | sort | md5sum' & done | sort -u | wc -l) = 1 ] && echo "hosts ok" || { echo "hosts differ"; exit 1; }
