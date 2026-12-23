#!/usr/bin/env bash
# The plugin in a real IntelliJ IDEA Community, driven with a real mouse and keyboard, in a container: nothing shows
# on your desktop. The harness comes from Modux (miguelperezcolom/modux, intellij-plugin/e2e): Xvfb + openbox, xdotool
# for the input, ImageMagick `import` for the screenshots, and the embedded pages read over JCEF's DevTools port.
#
# Needs Docker (about 5 GB of memory for the container), curl, Node 22 and, to build the plugin, the worker-codegen and
# worker-archetype modules in the local Maven repository (see README). One run takes a couple of minutes.
#
#   e2e/run.sh                 build the plugin, run every scenario
#   SKIP_BUILD=1 e2e/run.sh    reuse build/distributions
#   KEEP=1 e2e/run.sh          leave the IDE running afterwards (DevTools at http://127.0.0.1:9333/json)
#   E2E_DEVTOOLS_PORT=0        DevTools on a free port instead of 9333 (CI: runners share the host); E2E_DEVTOOLS_HOST
#                              the host address it is published on (default 127.0.0.1; a runner in a network namespace
#                              of its own reaches the host's published ports at another address); E2E_NAME names
#                              the container (default ec-ide-e2e)
#   E2E_MAX_SECONDS=1200       the IDE (and so the container) ends by itself after that long, even if this script
#                              is killed before it can remove it (a cancelled CI job)
#   IDE_HOME=/path e2e/run.sh  a Linux IntelliJ of your own instead of the one this plugin is built against
#
# Screenshots end up in build/e2e/shots, the IDE's log in build/e2e/home/log/idea.log.
set -euo pipefail
cd "$(dirname "$0")/.."
NAME=${E2E_NAME:-ec-ide-e2e}
export E2E_DEVTOOLS_PORT=${E2E_DEVTOOLS_PORT:-9333} E2E_DEVTOOLS_HOST=${E2E_DEVTOOLS_HOST:-127.0.0.1}
W=$PWD/build/e2e; P=$W/project; WF=$P/greet.ec.yaml

# E2E_GRADLE_ARGS: e.g. -Dmaven.repo.local=... when worker-codegen was installed into another local repository (CI)
gradle() { ./gradlew -q --no-daemon ${E2E_GRADLE_ARGS:-} "$@"; }
[ -n "${SKIP_BUILD:-}" ] || gradle buildPlugin
info=$([ -n "${IDE_HOME:-}" ] || gradle idePath)
GRADLE_IDE=$(sed -n 's/^ide=//p' <<< "$info"); VERSION=$(sed -n 's/^version=//p' <<< "$info")

# The IDE runs inside a Linux container: the one Gradle downloaded when that is a Linux build (CI), else the Linux
# build of the same version, downloaded once (checked against its published SHA-256) into ~/.cache/ide-e2e.
linux_ide() {
  if [ -n "${IDE_HOME:-}" ]; then echo "$IDE_HOME"; return; fi
  if [ "$(uname -s)" = Linux ] && [ -x "$GRADLE_IDE/bin/idea.sh" ] && [ -d "$GRADLE_IDE/jbr" ]; then echo "$GRADLE_IDE"; return; fi
  local suffix=""; [ "$(docker info --format '{{.Architecture}}')" = aarch64 ] && suffix=-aarch64
  local cache=${XDG_CACHE_HOME:-$HOME/.cache}/ide-e2e base="ideaIC-$VERSION$suffix"
  local dir=$cache/$base tgz=$cache/$base.tar.gz url="https://download.jetbrains.com/idea/$base.tar.gz"
  if [ ! -x "$dir/bin/idea.sh" ]; then
    mkdir -p "$cache"
    [ -f "$tgz" ] || { curl -fsSL --retry 3 -o "$tgz.part" "$url" && mv "$tgz.part" "$tgz"; }
    local want got; want=$(curl -fsSL --retry 3 "$url.sha256" | cut -d' ' -f1)
    got=$( (command -v sha256sum > /dev/null && sha256sum "$tgz" || shasum -a 256 "$tgz") | cut -d' ' -f1)
    [ "$want" = "$got" ] || { echo "SHA-256 of $tgz is $got, JetBrains publishes $want" >&2; rm -f "$tgz"; exit 1; }
    rm -rf "$dir.tmp"; mkdir -p "$dir.tmp"; tar -xzf "$tgz" -C "$dir.tmp" --strip-components 1; mv "$dir.tmp" "$dir"
  fi
  echo "$dir"
}
IDE=$(linux_ide)

docker build -q -t ide-e2e e2e > /dev/null
docker rm -f $NAME > /dev/null 2>&1 || true
rm -rf "$W"; mkdir -p "$W"/{home,plugins,project,shots}
cp -r e2e/project/. "$P/"; cp e2e/start.sh "$W/"
python3 -m zipfile -e "$(ls build/distributions/*.zip | head -1)" "$W/plugins"
[ -n "${KEEP:-}" ] || trap 'docker rm -f $NAME > /dev/null' EXIT
docker run -d --name $NAME --user "$(id -u):$(id -g)" --memory "${E2E_MEMORY:-5g}" --cpus "${E2E_CPUS:-2}" --shm-size 1g \
  --security-opt seccomp=unconfined -e E2E_VM_OPTIONS="${E2E_VM_OPTIONS:-}" -e E2E_MAX_SECONDS="${E2E_MAX_SECONDS:-}" -v "$IDE:/idea:ro" -v "$W:/work" \
  -p "$E2E_DEVTOOLS_HOST:$([ "$E2E_DEVTOOLS_PORT" = 0 ] || echo "$E2E_DEVTOOLS_PORT"):9333" \
  ide-e2e bash /work/start.sh /work/project /work/project/greet.ec.yaml > /dev/null
# E2E_DEVTOOLS_PORT=0: a free port (CI, where several runners share a host)
[ "$E2E_DEVTOOLS_PORT" != 0 ] || E2E_DEVTOOLS_PORT=$(docker port $NAME 9333/tcp | head -1 | sed 's/.*://')

x() { docker exec -e DISPLAY=:99 $NAME "$@"; }
shot() { x import -window root "/work/shots/$1.png"; }
cdp() { node e2e/cdp.mjs $NAME "$@"; }
graph() { cdp eventconductor-workflow-graph "$@"; }
form() { cdp eventconductor-form-editor "$@"; }
text() { tr -d '"'; }
nodes() { graph eval "\$all('.node[data-node]').map((n) => n.dataset.node).sort().join(' ')" | text; }
click() { x xdotool mousemove "$1" "$2" click 1; }
# where the text half of the split editor is: left of the graph, at the graph's height
text_editor() { read -r gx gy < <(graph where '[0, 200]'); echo $((gx - 300)) "$gy"; }
# polls "$@" until it prints $1 or $2 seconds pass; prints what it printed last
poll() { local want=$1 secs=$2 got=""; shift 2
  for _ in $(seq 1 "$secs"); do got=$("$@" 2> /dev/null || true); [ "$got" = "$want" ] && break; sleep 1; done; echo "$got"; }
failed=0
trap 'echo "FAIL  the harness stopped at line $LINENO (see build/e2e/shots)"; shot stopped || true' ERR
check() { if [ "$2" = "$3" ]; then echo "ok    $1"; else echo "FAIL  $1: expected '$3', got '$2'"; failed=1; fi; }

# 1. A workflow opened while the IDE indexes (the project's first start): one graph, with the definition's steps.
check "the graph editor opens" "$(poll 1 120 graph count)" 1
check "the graph shows the definition's steps" "$(poll 'end start wait' 30 nodes)" "end start wait"
sleep 20   # until the indexing ends: a provider that is not DumbAware adds a second editor then (seen in Modux)
shot 1-open
check "still one graphical editor once indexing ends" "$(graph count)" 1

# 2. Run locally from the graph's toolbar: the runner is downloaded and runs the definition in a process of its own
#    (.run/greet.run.xml adds --no-input and --save-scenario, so the run leaves a file behind).
read -r X Y < <(graph where "\$one('button.run-local')"); click "$X" "$Y"
runs=""   # the runner processes the click started, by pid
for _ in $(seq 1 600); do
  runs=$(printf '%s\n' $runs $(x pgrep -f eventconductor-runner || true) | sort -u)
  [ -s "$W/greet.scenario.yaml" ] && [ -z "$(x pgrep -f eventconductor-runner || true)" ] && break; sleep 0.25
done
sleep 2; shot 2-run-locally
check "Run locally runs the workflow to its end" "$(grep -qi 'status: "COMPLETED"' "$W/greet.scenario.yaml" 2> /dev/null && echo yes || echo no)" yes
check "one click, one run" "$(printf '%s\n' $runs | grep -c . || true)" 1

# 3. Text -> graph: the END step renamed in the YAML (line 11, "  - id: end") is renamed in the graph.
#    The caret moves to 11:9 only once Go to Line has closed, after its Return: on a loaded runner a shift+End
#    sent before that selected nothing, and "finish" landed next to "end" (#973). So: wait for the dialog to go,
#    check the edit in the saved file, and undo and retry when it did not land.
line11() { sed -n 11p "$WF"; }
read -r X Y < <(text_editor); click "$X" "$Y"
for attempt in 1 2 3; do
  x xdotool key ctrl+g; x xdotool search --sync --onlyvisible --name 'Go to Line' > /dev/null
  x xdotool key ctrl+a; x xdotool type --delay 30 '11:9'; x xdotool key Return
  for _ in $(seq 1 40); do x xdotool search --onlyvisible --name 'Go to Line' > /dev/null 2>&1 || break; sleep 0.25; done
  sleep 1
  x xdotool key shift+End; sleep 0.5; x xdotool type --delay 30 finish; sleep 0.5
  x xdotool key ctrl+s; sleep 1
  [ "$(line11)" = "  - id: finish" ] && break
  echo "note  attempt $attempt left line 11 as '$(line11)': undoing it and trying again"
  for _ in $(seq 1 12); do
    [ "$(line11)" = "  - id: end" ] && break
    x xdotool key ctrl+z; sleep 0.3; x xdotool key ctrl+s; sleep 0.5
  done
done
check "the YAML edit is in the file" "$(line11)" "  - id: finish"
check "an edit of the YAML redraws the graph" "$(poll 'finish start wait' 15 nodes)" "finish start wait"
shot 3-yaml-edited

# 4. Graph -> text: an ACTION dragged from the palette onto an empty spot of the canvas is a new step in the file.
read -r PX PY < <(graph where "\$one('.palette-item[data-type=\"ACTION\"]')")
read -r CX CY < <(graph where "(() => { const r = \$one('svg.canvas').getBoundingClientRect();
  const bottom = Math.max(r.top, ...\$all('.node[data-node]').map((n) => n.getBoundingClientRect().bottom));
  return [r.left + r.width / 2, Math.min(r.bottom - 40, bottom + 90)]; })()")
x xdotool mousemove "$PX" "$PY" mousedown 1
for i in 1 2 3 4 5 6 7 8; do x xdotool mousemove $((PX + (CX - PX) * i / 8)) $((PY + (CY - PY) * i / 8)); done
x xdotool mouseup 1
check "a palette drop adds a node" "$(poll 4 10 graph eval "\$all('.node[data-node]').length")" 4
read -r X Y < <(text_editor); click "$X" "$Y"; x xdotool key ctrl+s; sleep 2
shot 4-palette-added
check "the new step is in the file" "$(grep -c 'type: ACTION' "$WF" || true)" 1
check "and the renamed one too" "$(grep -c 'id: finish' "$WF" || true)" 1

# 5. A form definition opens in the form editor, with its fields.
x xdotool key ctrl+shift+n; sleep 2; x xdotool type --delay 40 contact.ecform; sleep 3; x xdotool key Return
check "the form editor opens" "$(poll 1 60 form count)" 1
check "the form editor lists the fields" \
  "$(poll 'Full name|Email|Message|Subscribe to the newsletter' 20 form eval "\$all('.field-name').map((e) => e.textContent.trim()).join('|')" | text)" \
  'Full name|Email|Message|Subscribe to the newsletter'
check "and the workflow still has one graph" "$(graph count)" 1
shot 5-form

# 6. Nothing of the plugin's went wrong on the way: no logged error with the plugin's classes in its stack.
errors=$(awk '/ ERROR - /{e=$0; n=40; next} n>0{n--; if (/com\.eventconductor/) {print e; n=0}}' "$W/home/log/idea.log" | sort -u)
[ -z "$errors" ] || echo "$errors"
check "no plugin errors in idea.log" "$(printf '%s' "$errors" | grep -c . || true)" 0
exit $failed
