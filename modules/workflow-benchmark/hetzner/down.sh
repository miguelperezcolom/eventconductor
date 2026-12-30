#!/bin/bash
# deletes everything these scripts created in the ec-stress project, and checks that nothing is left
source "$(dirname "$0")/lib.sh"
for i in $(hcloud server list -l use=ec-stress -o noheader -o columns=id); do hcloud server delete $i & done; wait
hcloud firewall delete ec-stress 2>/dev/null; hcloud network delete ec-stress 2>/dev/null; hcloud ssh-key delete ec-stress 2>/dev/null
rm -f ready.txt; left=$(hcloud server list -o noheader; hcloud volume list -o noheader; hcloud primary-ip list -o noheader; hcloud load-balancer list -o noheader); [ -z "$left" ] && echo "PASS nothing left" || { echo "LEFT: $left"; exit 1; }
