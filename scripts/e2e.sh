#!/usr/bin/env bash
# End-to-end test: a USB phone as coordinator + the x86_64 emulator as worker, over adb tunnels.
#
#   scripts/e2e.sh --coordinator <adb-serial> --model <file name on the phone> [--apk <apk>] [--keep-emulator]
#
# Checks: worker start → Waiting, model load across both devices (exact plan, both hold layers),
# worker phases Receiving/Loaded/Computing, a chat completion, the speed test, an agent task that
# writes a file, auto-recovery after the worker restarts, and cleanup back to how it started.
#
# The app is driven through its TestControl receiver (adb shell only, see AndroidManifest.xml).
set -euo pipefail

ADB=${ADB:-$(command -v adb || echo /opt/android-sdk/platform-tools/adb)}
SDK=${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}
AVD=${AVD:-pocketcluster-worker}
EMU_PORT=5560
EMU=emulator-$EMU_PORT
PKG=com.rokapps.pocketcluster
COORD="" MODEL="" APK="" KEEP_EMU=0
# Devices that must never be touched by this script (in use for other testing).
REFUSE=${E2E_REFUSE:-"192.168.0.155"}

while [ $# -gt 0 ]; do
  case $1 in
    --coordinator) COORD=$2; shift 2 ;;
    --model) MODEL=$2; shift 2 ;;
    --apk) APK=$2; shift 2 ;;
    --keep-emulator) KEEP_EMU=1; shift ;;
    *) echo "unknown argument $1" >&2; exit 2 ;;
  esac
done
[ -n "$COORD" ] && [ -n "$MODEL" ] || { sed -n '2,10p' "$0"; exit 2; }
for r in $REFUSE; do
  case $COORD in *"$r"*) echo "refusing to use $COORD (listed in E2E_REFUSE)" >&2; exit 2 ;; esac
done

pass=0 fail=0
ok()   { echo "  ✓ $*"; pass=$((pass+1)); }
bad()  { echo "  ✗ $*"; fail=$((fail+1)); }
step() { echo; echo "== $*"; }

# cmd <serial> <command> [arg] → JSON reply
cmd() {
  local out
  out=$("$ADB" -s "$1" shell am broadcast -a $PKG.TEST -n $PKG/.core.TestControl --es cmd "$2" ${3:+--es arg "'$3'"} 2>/dev/null | tr -d '\r')
  sed -n 's/.*data="\(.*\)"$/\1/p' <<<"$out" | sed 's/\\"/"/g'
}
json() { python3 -c "import json,sys; d=json.loads(sys.argv[1]); print(eval(sys.argv[2], {}, {'d': d}))" "$1" "$2"; }
# wait_for <seconds> <description> <python expr over d=state> [serial]
wait_for() {
  local secs=$1 what=$2 expr=$3 dev=${4:-$COORD} st
  for _ in $(seq 1 "$secs"); do
    st=$(cmd "$dev" state)
    if [ -n "$st" ] && [ "$(json "$st" "$expr" 2>/dev/null)" = "True" ]; then ok "$what"; LAST="$st"; return 0; fi
    sleep 1
  done
  bad "$what (timed out after ${secs}s)"; LAST="$st"; echo "    last state: ${st:0:600}"; return 1
}
worker_status() { curl -s -m 3 "http://127.0.0.1:28051/status"; }

BOOTED=0
cleanup() {
  step "Cleanup"
  cmd "$COORD" server-stop >/dev/null || true
  [ -n "${PEER:-}" ] && { cmd "$COORD" peer-deselect "$PEER" >/dev/null || true; }
  [ "${ADDED_PEER:-0}" = 1 ] && { cmd "$COORD" peer-remove "$PEER" >/dev/null || true; }
  [ -n "${AUTO_BEFORE:-}" ] && cmd "$COORD" agent-auto "$AUTO_BEFORE" >/dev/null || true
  cmd "$EMU" worker-stop >/dev/null 2>&1 || true
  "$ADB" -s "$COORD" reverse --remove tcp:28051 2>/dev/null || true
  "$ADB" -s "$COORD" reverse --remove tcp:28052 2>/dev/null || true
  "$ADB" -s "$COORD" forward --remove tcp:18080 2>/dev/null || true
  "$ADB" -s "$EMU" forward --remove-all 2>/dev/null || true
  if [ $BOOTED = 1 ] && [ $KEEP_EMU = 0 ]; then "$ADB" -s "$EMU" emu kill >/dev/null 2>&1 || true; fi
  echo; echo "passed $pass, failed $fail"
}
trap cleanup EXIT

step "Devices"
"$ADB" -s "$COORD" get-state >/dev/null || { echo "coordinator $COORD not connected" >&2; exit 1; }
if ! "$ADB" -s "$EMU" get-state >/dev/null 2>&1; then
  echo "  booting emulator $AVD on port $EMU_PORT"
  # Fully detached (own session, no stdin): a plain `nohup … &` died silently when the script ran without a tty.
  ANDROID_SDK_ROOT=$SDK ANDROID_HOME=$SDK setsid nohup "$SDK/emulator/emulator" -avd "$AVD" -no-window -no-audio -no-snapshot \
    -no-boot-anim -gpu swiftshader_indirect -port $EMU_PORT </dev/null >"${TMPDIR:-/tmp}/pocketcluster-e2e-emulator.log" 2>&1 &
  BOOTED=1
  timeout 180 "$ADB" -s "$EMU" wait-for-device || { echo "emulator did not come up; see ${TMPDIR:-/tmp}/pocketcluster-e2e-emulator.log" >&2; exit 1; }
  until [ "$("$ADB" -s "$EMU" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ]; do sleep 2; done
fi
ok "coordinator $COORD and worker $EMU up"
if [ -n "$APK" ]; then
  "$ADB" -s "$COORD" install -r "$APK" >/dev/null && "$ADB" -s "$EMU" install -r "$APK" >/dev/null && ok "installed $APK on both"
fi
for d in "$COORD" "$EMU"; do "$ADB" -s "$d" shell am start -n $PKG/.MainActivity >/dev/null; done
sleep 3
AUTO_BEFORE=off

step "Worker"
cmd "$EMU" worker-start >/dev/null
"$ADB" -s "$EMU" forward tcp:28051 tcp:28051 >/dev/null
"$ADB" -s "$EMU" forward tcp:28052 tcp:28052 >/dev/null
"$ADB" -s "$COORD" reverse tcp:28051 tcp:28051 >/dev/null
"$ADB" -s "$COORD" reverse tcp:28052 tcp:28052 >/dev/null
wait_for 30 "worker waiting for a coordinator" "d['workerPhase'] == 'Waiting'" "$EMU"
st=$(worker_status); [[ "$st" == *'"thermal"'* ]] && ok "worker /status carries battery/thermal: $(json "$st" "d.get('tempC'), d.get('thermal')")" || bad "no health in /status"

step "Coordinator"
PEER="manual:127.0.0.1:28051"
st=$(cmd "$COORD" state)
if [ "$(json "$st" "any(p['id']=='$PEER' for p in d['peers'])")" != True ]; then cmd "$COORD" peer-add 127.0.0.1:28051 >/dev/null; ADDED_PEER=1; fi
cmd "$COORD" peer-select "$PEER" >/dev/null
wait_for 20 "peer online as worker" "any(p['id']=='$PEER' and p['online'] and p['role']=='worker' for p in d['peers'])"
r=$(cmd "$COORD" server-start "$MODEL"); [[ "$r" == *error* ]] && { bad "server-start: $r"; exit 1; }
wait_for 50 "worker receives weights" "d['workerPhase'] in ('Receiving','Loaded','Computing')" "$EMU" || true
wait_for 400 "server ready" "d['server'] == 'Ready'"
echo "    plan: $(json "$LAST" "[(s['device'], s['layers'], s['loadMb'], s['output']) for s in d['plan']]") split=$(json "$LAST" "d['tensorSplit']")"
[ "$(json "$LAST" "d['exact'] and len(d['plan']) == 2 and all(s['layers'] for s in d['plan'])")" = True ] && ok "exact plan, both devices hold layers" || bad "plan not exact / a device has no layers"
wait_for 20 "worker reports model loaded" "d['workerPhase'] in ('Loaded','Computing')" "$EMU"

step "Generation"
"$ADB" -s "$COORD" forward tcp:18080 tcp:8080 >/dev/null
KEY=$("$ADB" -s "$COORD" shell run-as $PKG cat shared_prefs/cluster.xml | sed -n 's/.*name="apiKey">\([^<]*\)<.*/\1/p')
( sleep 2; for _ in 1 2 3 4 5 6; do worker_status | python3 -c "import json,sys; print(json.load(sys.stdin).get('activityPhase'))"; sleep 1; done ) > /tmp/e2e-phases.$$ &
out=$(curl -s -m 300 http://127.0.0.1:18080/v1/chat/completions -H "Authorization: Bearer $KEY" -H 'Content-Type: application/json' \
  -d '{"messages":[{"role":"user","content":"Count from 1 to 30, comma separated. /no_think"}],"max_tokens":150}')
wait
tps=$(json "$out" "round(d['timings']['predicted_per_second'],1)" 2>/dev/null || echo "")
[ -n "$tps" ] && ok "chat completion: $tps tok/s — $(json "$out" "repr(d['choices'][0]['message']['content'][:60])")" || bad "chat completion failed: ${out:0:300}"
grep -q Computing /tmp/e2e-phases.$$ && ok "worker showed Computing during generation" || bad "worker never showed Computing ($(tr '\n' ' ' < /tmp/e2e-phases.$$))"
rm -f /tmp/e2e-phases.$$

step "Speed test"
cmd "$COORD" speedtest >/dev/null
wait_for 300 "speed test recorded" "len(d['speed']) > 0 and d['speed'][0]['at'] > $(date +%s)000 - 300000"
echo "    $(json "$LAST" "'pp %.1f tok/s, tg %.1f tok/s' % (d['speed'][0]['pp'], d['speed'][0]['tg'])")"

step "Agent"
cmd "$COORD" agent-project e2e >/dev/null
cmd "$COORD" agent-reset >/dev/null
cmd "$COORD" agent-auto on >/dev/null
cmd "$COORD" agent-send "Create a file named hello.txt containing exactly the word hi. Use write_file." >/dev/null
wait_for 400 "agent task finished" "not d['agentRunning']" || true
"$ADB" -s "$COORD" shell run-as $PKG cat files/workspace/e2e/hello.txt 2>/dev/null | grep -qi hi \
  && ok "agent wrote hello.txt" || { bad "hello.txt missing"; json "$LAST" "'\n'.join(d['agentEvents'])" | sed 's/^/    /'; }
cmd "$COORD" agent-auto off >/dev/null
cmd "$COORD" agent-project scratch >/dev/null

step "Auto-recover"
cmd "$EMU" worker-stop >/dev/null; sleep 3; cmd "$EMU" worker-start >/dev/null
wait_for 60 "coordinator notices and reloads" "d['server'] == 'Loading' or (d['server'] == 'Ready' and d['note'].startswith('Recovered'))" || true
wait_for 400 "server ready again after recovery" "d['server'] == 'Ready' and d['note'].startswith('Recovered')"
echo "    note: $(json "$LAST" "d['note']")"

[ $fail = 0 ]
