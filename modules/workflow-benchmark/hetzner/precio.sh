#!/bin/bash
# real prices of this account, and what each layout costs per hour. Creates nothing.
source "$(dirname "$0")/lib.sh"
hcloud server-type list -o json | LOC=$LOC python3 -c 'import json,sys,os
loc=os.environ["LOC"]; p={}
for t in json.load(sys.stdin):
    for q in t["prices"]:
        if q["location"]==loc: p[t["name"]]=(t["cores"],t["memory"],float(q["price_hourly"]["net"]))
for n in ("ccx13","ccx23","ccx33","ccx43"): print(n,p.get(n,"NOT AVAILABLE in "+loc))
a,b=p["ccx23"][2],p["ccx33"][2]
for n in (1,2,4,8): print(f"nodes={n}: {(3+1+1+n)*a+b:.2f} EUR/h net, {5+n+1} servers, {4*(5+n)+8} vCPU")
for n in (1,2,4,8): print(f"shards={n}: {(3+1+n)*a+(1+n)*b:.2f} EUR/h net, {5+2*n} servers, {4*(4+n)+8*(1+n)} vCPU")'
