#!/usr/bin/env bash
#
# Run the chaos test ITERATIONS times against one deployed cluster.
#
# Deploying the cluster (kind + asp-platform + chaos-mesh) costs more of a job
# than a green test run does, so one deployed cluster serves several test
# iterations: each iteration gets a fresh chao-test pod and a fresh chaos
# workflow and has its own verdict. That multiplies the samples per
# runner-minute without more concurrent jobs.
#
# The job fails fast on the first failing iteration: the test pod, the client
# data dir and the cluster are then still in the failing iteration's state, so
# the existing forensic collection works unchanged. Green iterations leave
# only their harness log behind (iterations/iter-N.log), with the iteration's
# clock next to it (iter-N.timing) for scripts/extract_metrics.py.
#
# Iterations are NOT statistically independent - the cluster carries whatever
# the previous iterations' chaos left behind - which is fine for hunting
# failures, but a failure in iteration N > 1 must be read with the earlier
# iterations of the same job in mind.
#
# Usage: run-iterations.sh <test-name> <chaos-mesh-config>
# Env:   REPO_PATH    repository root
#        ITERATIONS   number of iterations, default 1
#        plus whatever run-chao-test.sh needs (MAIN_CLASS, SEND_MSG_COUNT, ...)
set -u

REPO_PATH=${REPO_PATH:?REPO_PATH is required}
TEST_NAME=${1:?usage: run-iterations.sh <test-name> <chaos-mesh-config>}
CHAOS_CONFIG=${2:?usage: run-iterations.sh <test-name> <chaos-mesh-config>}
ITERATIONS=${ITERATIONS:-1}
CHAOS_NS=chaos-mesh
APP_NS=pulsar-cluster
WORKFLOW=asp-platform
LOG_DIR="$REPO_PATH/iterations"
# The harness can log its first error with its last line, so the first-failure watcher may
# have just started a copy (a second or two) when the iteration ends. This is how long the
# end of an iteration waits for the watcher before stopping it.
WATCHER_GRACE_SECONDS=10

if ! [[ "$ITERATIONS" =~ ^[0-9]+$ ]] || [ "$ITERATIONS" -lt 1 ]; then
  echo "ITERATIONS must be a positive integer, got '$ITERATIONS'"
  exit 2
fi

rm -rf "$LOG_DIR"
mkdir -p "$LOG_DIR"

# The chaos a finished Workflow injected is over, but the Workflow object
# stays and re-applying an unchanged YAML is a no-op: it would not run again.
# Drop it, drop the test pod, then let the platform settle so the next
# iteration starts from a healthy cluster.
cleanup_after_iteration() {
  local failed_iteration=$1
  if ! kubectl -n "$CHAOS_NS" delete workflow "$WORKFLOW" \
      --ignore-not-found --wait=true --timeout=120s; then
    echo "ERROR: could not delete the finished chaos workflow $WORKFLOW"
    return 1
  fi
  local left=unknown
  for _ in $(seq 1 30); do
    left=$(kubectl -n "$CHAOS_NS" get podchaos,networkchaos,stresschaos,iochaos \
        --no-headers 2>/dev/null | wc -l | tr -d ' ')
    [ "${left:-0}" -eq 0 ] && break
    sleep 2
  done
  echo "chaos objects left after cleanup: $left"
  kubectl -n "$APP_NS" delete pod chao-test --ignore-not-found --wait=true --timeout=120s

  # !job-name: the platform's init Jobs (e.g. bookie-bk-init) leave a Completed
  # pod behind that carries the cluster label but is never Ready.
  echo "waiting up to 300s for the platform pods to be Ready again"
  if ! kubectl -n "$APP_NS" wait pod -l 'cluster=pulsar-asp,!job-name' \
      --for=condition=Ready --timeout=300s; then
    echo "ERROR: the platform did not recover after iteration $failed_iteration"
    kubectl -n "$APP_NS" get pods
    return 1
  fi
  check_zookeeper_reachability "$failed_iteration" || return 1
  sleep 15
}

# A broker that can no longer reach ZooKeeper still passes the readiness probe
# and keeps serving from memory, but it is not registered any more: every later
# iteration would silently run against a cluster the scenario does not
# describe. Seen with a network partition whose rules outlived the chaos.
check_zookeeper_reachability() {
  local pod pods
  pods=$(kubectl -n "$APP_NS" get pods -l 'cluster=pulsar-asp,component=broker,!job-name' -o name)
  for pod in $pods; do
    pod=${pod#pod/}
    # three short attempts: a broker that is still reconnecting needs a moment
    if ! kubectl -n "$APP_NS" exec "$pod" -- bash -c \
        'for i in 1 2 3; do timeout 3 bash -c "echo > /dev/tcp/pulsar-asp-zookeeper/2181" 2>/dev/null && exit 0; sleep 2; done; exit 1' \
        >/dev/null 2>&1; then
      echo "ERROR: $pod cannot open a TCP connection to ZooKeeper (pulsar-asp-zookeeper:2181) after iteration $1"
      return 1
    fi
  done
}

VERDICTS=()
for i in $(seq 1 "$ITERATIONS"); do
  if [ "$i" -gt 1 ]; then
    echo "=== iteration $i/$ITERATIONS: cleaning up after iteration $((i - 1)) ($(date -u +%H:%M:%SZ)) ==="
    if ! cleanup_after_iteration "$((i - 1))"; then
      echo "iteration-summary: ${VERDICTS[*]} iter-$i=not-run (cleanup failed, see the ERROR line above)"
      exit 2
    fi
  fi

  iteration_start=$(date +%s)
  echo "=== iteration $i/$ITERATIONS start ($(date -u +%H:%M:%SZ)) test=$TEST_NAME chaos=$CHAOS_CONFIG ==="
  # The bookie-stdout and force-GC helpers started by the first iteration keep
  # running for the whole job; later iterations only create the test pod.
  SKIP_HELPERS=0
  [ "$i" -gt 1 ] && SKIP_HELPERS=1
  export SKIP_HELPERS
  # A fresh consumer group per iteration. The topics are recreated from offset
  # 0, but a surviving group would bring its committed offsets back: KoP only
  # flags a fetch position that is beyond the log end, so a consumer resuming
  # at an old offset inside the new log would silently skip the records before
  # it and the verdict would report them as lost.
  GROUP_ID="group-$i"
  export GROUP_ID
  "$REPO_PATH/scripts/run-chao-test.sh"
  pod_created=$(date +%s)
  kubectl -n "$APP_NS" get pods

  # From here on a watcher follows the test pod's output and, on the harness's first error
  # line, copies the client logs on the kind node aside before they can rotate away
  # (scripts/first-failure-watch.sh).
  bash "$REPO_PATH/scripts/first-failure-watch.sh" "$i" > "$LOG_DIR/iter-$i.first-failure.log" 2>&1 &
  WATCHER_PID=$!

  sleep 30
  chaos_applied=$(date +%s)
  kubectl -n "$CHAOS_NS" apply -f "$CHAOS_CONFIG"
  echo "chaos-mesh workflows:"
  kubectl -n "$CHAOS_NS" get workflow
  echo "chaos-mesh workflownodes:"
  kubectl -n "$CHAOS_NS" get workflownode --selector="chaos-mesh.org/workflow=$WORKFLOW"

  "$REPO_PATH/scripts/wait-workflow-completion.sh"
  rc=$?
  test_done=$(date +%s)
  # When the chaos really ran: the Workflow object is still there (the next iteration's
  # cleanup deletes it) and states its own start and finish. The wait above ends with the
  # test pod, which usually outlives the chaos, so this is the only honest chaos end time.
  read -r chaos_start_time chaos_finish_time <<< "$(kubectl -n "$CHAOS_NS" get workflow "$WORKFLOW" \
      -o jsonpath='{.status.startTime} {.status.finishTime}' 2>/dev/null)"
  for _ in $(seq 1 "$WATCHER_GRACE_SECONDS"); do
    kill -0 "$WATCHER_PID" 2>/dev/null || break
    sleep 1
  done
  kill "$WATCHER_PID" 2>/dev/null
  wait "$WATCHER_PID" 2>/dev/null
  kubectl -n "$APP_NS" logs chao-test > "$LOG_DIR/iter-$i.log"
  # The iteration's clock, read by scripts/extract_metrics.py.
  {
    echo "iteration=$i"
    echo "iteration_start=$iteration_start"
    echo "pod_created=$pod_created"
    echo "chaos_applied=$chaos_applied"
    echo "chaos_start_time=$chaos_start_time"
    echo "chaos_finish_time=$chaos_finish_time"
    echo "test_done=$test_done"
  } > "$LOG_DIR/iter-$i.timing"

  if [ "$rc" -eq 0 ]; then
    VERDICTS+=("iter-$i=true")
  else
    VERDICTS+=("iter-$i=false")
    echo "iteration-summary: ${VERDICTS[*]}"
    echo "iteration $i FAILED - stopping here (fail-fast): the test pod, the client data"
    echo "and the cluster are left in this iteration's state for the forensic collection"
    exit 1
  fi
done

echo "iteration-summary: ${VERDICTS[*]}"
echo "all $ITERATIONS iterations passed"
