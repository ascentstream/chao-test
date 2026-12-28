#!/usr/bin/env bash
#
# Cold-restart durability, one job: an exactly-once run under the usual chaos, then every
# broker is restarted, then a fresh read_committed group replays the topics from the
# beginning. What phase one committed must all come back - exactly once - and nothing else;
# a record lost by the restart, or an aborted batch resurfacing from reloaded state, turns
# the job red. Only the online verdict was ever checked before; what a broker reconstructs
# from its ledgers after a restart was not.
#
# Usage: run-durability.sh <test-name> <chaos-mesh-config>
# Env:   REPO_PATH    repository root
#        plus whatever run-chao-test.sh needs (SEND_MSG_COUNT, ...)
set -u

REPO_PATH=${REPO_PATH:?REPO_PATH is required}
TEST_NAME=${1:?usage: run-durability.sh <test-name> <chaos-mesh-config>}
CHAOS_CONFIG=${2:?usage: run-durability.sh <test-name> <chaos-mesh-config>}
CHAOS_NS=chaos-mesh
APP_NS=pulsar-cluster
LOG_DIR=${ITER_LOG_DIR:-$REPO_PATH/iterations}
# shellcheck source=scripts/cluster-state.sh
. "$REPO_PATH/scripts/cluster-state.sh"

# The harness can log its first error with its last line, so the first-failure watcher may
# have just started a copy when a phase ends; this is how long the end waits for it.
WATCHER_GRACE_SECONDS=10

mkdir -p "$LOG_DIR"

stop_watcher() {
  for _ in $(seq 1 "$WATCHER_GRACE_SECONDS"); do
    kill -0 "$1" 2>/dev/null || break
    sleep 1
  done
  kill "$1" 2>/dev/null
  wait "$1" 2>/dev/null
}

timing_of() {
  # $1 phase number, $2.. label=value pairs
  local number=$1
  shift
  {
    echo "iteration=$number"
    for pair in "$@"; do
      echo "$pair"
    done
  } > "$LOG_DIR/iter-$number.timing"
}

# ---------- phase 1: one exactly-once iteration under the chaos ----------
phase1_start=$(date +%s)
SKIP_HELPERS=0 "$REPO_PATH/scripts/run-chao-test.sh"
pod_created=$(date +%s)
kubectl -n "$APP_NS" get pods
bash "$REPO_PATH/scripts/first-failure-watch.sh" 1 > "$LOG_DIR/iter-1.first-failure.log" 2>&1 &
WATCHER_PID=$!
sleep 30
chaos_applied=$(date +%s)
kubectl -n "$CHAOS_NS" apply -f "$CHAOS_CONFIG"
echo "chaos-mesh workflows:"
kubectl -n "$CHAOS_NS" get workflow
"$REPO_PATH/scripts/wait-workflow-completion.sh"
produce_rc=$?
phase1_done=$(date +%s)
read -r chaos_start_time chaos_finish_time <<< "$(kubectl -n "$CHAOS_NS" get workflow asp-platform \
    -o jsonpath='{.status.startTime} {.status.finishTime}' 2>/dev/null)"
stop_watcher "$WATCHER_PID"
kubectl -n "$APP_NS" logs chao-test > "$LOG_DIR/iter-1.log"
timing_of 1 "iteration_start=$phase1_start" "pod_created=$pod_created" \
  "chaos_applied=$chaos_applied" "chaos_start_time=$chaos_start_time" \
  "chaos_finish_time=$chaos_finish_time" "test_done=$phase1_done"

if [ "$produce_rc" -ne 0 ]; then
  echo "durability-summary: produce=false replay=not-run"
  echo "phase 1 FAILED - the cluster is left in its state for the forensic collection"
  exit 1
fi
echo "durability-summary: produce=true"

# no chaos may be left running while the cluster restarts and the replay reads
drop_chaos

# ---------- phase 2: restart every broker, then replay from the beginning ----------
echo "restarting every broker ($(date -u +%H:%M:%SZ))"
brokers=$(kubectl -n "$APP_NS" get pods -l 'cluster=pulsar-asp,component=broker,!job-name' \
    -o name | wc -l | tr -d ' ')
kubectl -n "$APP_NS" delete pod -l 'cluster=pulsar-asp,component=broker'
if ! wait_for_brokers "$brokers" || ! wait_platform_ready "after the cold restart"; then
  echo "durability-summary: produce=true replay=not-run (cluster did not recover)"
  exit 2
fi
kubectl -n "$APP_NS" delete pod chao-test --ignore-not-found --wait=true --timeout=120s

phase2_start=$(date +%s)
SKIP_HELPERS=1 MAIN_CLASS=com.ascentsream.tests.kop.ReplayConsumerMessaging GROUP_ID=group-replay \
  "$REPO_PATH/scripts/run-chao-test.sh"
replay_pod_created=$(date +%s)
bash "$REPO_PATH/scripts/first-failure-watch.sh" 2 > "$LOG_DIR/iter-2.first-failure.log" 2>&1 &
WATCHER_PID=$!
"$REPO_PATH/scripts/wait-workflow-completion.sh"
replay_rc=$?
phase2_done=$(date +%s)
stop_watcher "$WATCHER_PID"
kubectl -n "$APP_NS" logs chao-test > "$LOG_DIR/iter-2.log"
timing_of 2 "iteration_start=$phase2_start" "pod_created=$replay_pod_created" \
  "test_done=$phase2_done"

if [ "$replay_rc" -eq 0 ]; then
  echo "durability-summary: produce=true replay=true"
  echo "all durability phases passed"
else
  echo "durability-summary: produce=true replay=false"
  exit 1
fi
