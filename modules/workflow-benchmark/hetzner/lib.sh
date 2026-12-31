# shared by every script. Only ever talks to the Hetzner project of the context `ec-stress`.
HZ="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"; cd "$HZ"
export HCLOUD_CONTEXT=ec-stress; LOC=${LOC:-hel1}; V=${V:-2.63.1}; KEY=$HZ/key
[ -z "${HCLOUD_TOKEN:-}" ] || { echo "HCLOUD_TOKEN is set and would win over the context: unset it"; exit 1; }
command -v hcloud >/dev/null || on_load=1
[ -n "${on_load:-}" ] || hcloud context list -o noheader 2>/dev/null | grep -qw ec-stress || { echo "no key yet: hcloud context create ec-stress"; exit 1; }
S="ssh -i $KEY -o StrictHostKeyChecking=accept-new -o UserKnownHostsFile=$HZ/known_hosts -o LogLevel=ERROR -o ConnectTimeout=10 -o ServerAliveInterval=15"
ip(){ awk -v n="$1" '$1==n{print $2}' servers.txt; }      # public address
priv(){ awk -v n="$1" '$1==n{print $3}' servers.txt; }    # private address
on(){ local n=$1; shift; $S root@"$(ip "$n")" "$@"; }
names(){ awk '{print $1}' servers.txt; }
refresh(){ hcloud server list -l use=ec-stress -o json | python3 -c 'import json,sys
for s in sorted(json.load(sys.stdin),key=lambda s:s["name"]): print(s["name"],s["public_net"]["ipv4"]["ip"],s["private_net"][0]["ip"] if s["private_net"] else "-",s["server_type"]["name"])' > servers.tmp && mv servers.tmp servers.txt; }
PGARGS="-c shared_buffers=4GB -c max_connections=400 -c synchronous_commit=on -c max_wal_size=8GB -c checkpoint_timeout=15min -c wal_compression=on -c plan_cache_mode=force_custom_plan"
