#!/usr/bin/env bash
# Shared cluster-state helpers of the runner scripts (run-iterations.sh, run-durability.sh,
# run-baseline.sh). Sourced, not executed: every function talks to kubectl with the fixed
# cluster names of the chao-test deployment.
#
# Environment of the sourcing script:
#   APP_NS     the platform namespace, default pulsar-cluster
#   CHAOS_NS   the chaos-mesh namespace, default chaos-mesh

APP_NS=${APP_NS:-pulsar-cluster}
CHAOS_NS=${CHAOS_NS:-chaos-mesh}

# A broker that can no longer reach ZooKeeper still passes its readiness probe
# and keeps serving from memory, but it is not registered any more: every later
# iteration would silently run against a cluster the scenario does not describe.
# Seen with a network partition whose rules outlived the chaos.
check_zookeeper_reachability() {
  local label=${1:-after the chaos}
  local pod pods
  pods=$(kubectl -n "$APP_NS" get pods -l 'cluster=pulsar-asp,component=broker,!job-name' -o name)
  for pod in $pods; do
    pod=${pod#pod/}
    # three short attempts: a broker that is still reconnecting needs a moment
    if ! kubectl -n "$APP_NS" exec "$pod" -- bash -c \
        'for i in 1 2 3; do timeout 3 bash -c "echo > /dev/tcp/pulsar-asp-zookeeper/2181" 2>/dev/null && exit 0; sleep 2; done; exit 1' \
        >/dev/null 2>&1; then
      echo "ERROR: $pod cannot open a TCP connection to ZooKeeper (pulsar-asp-zookeeper:2181) $label"
      return 1
    fi
  done
}

# Pods Ready is not the same as brokers able to find each other. Brokers address each
# other by per-pod name, and right after a restart that name still answers "not found"
# for a while after the pod is Ready (2026-12-26, cold restart before the durability
# replay: 5 and 11 seconds after Ready) - and every JVM that asked remembers the answer
# for 10 s. A reader started in that window waits that long for its coordinator.
check_brokers_addressable() {
  local label=${1:-after the chaos}
  local pods names pod round failed
  pods=$(kubectl -n "$APP_NS" get pods -l 'cluster=pulsar-asp,component=broker,!job-name' -o name)
  names=""
  for pod in $pods; do
    names="$names ${pod#pod/}.pulsar-asp-broker-headless.$APP_NS.svc.cluster.local"
  done
  for round in $(seq 1 30); do
    failed=""
    for pod in $pods; do
      pod=${pod#pod/}
      # opening the binary port by name goes through the same resolver the broker's JVM uses
      if ! kubectl -n "$APP_NS" exec "$pod" -- bash -c \
          "for name in$names; do timeout 3 bash -c \"echo > /dev/tcp/\$name/6650\" 2>/dev/null || exit 1; done" \
          >/dev/null 2>&1; then
        failed="$failed $pod"
      fi
    done
    [ -z "$failed" ] && return 0
    if [ "$round" -eq 1 ]; then
      echo "brokers not yet reachable by name, waiting (30 tries, 2 s apart):$failed"
    fi
    [ "$round" -lt 30 ] && sleep 2
  done
  echo "ERROR:$failed cannot reach every broker by its per-pod name $label"
  return 1
}

# Waits until every platform pod is Ready again and every broker can reach ZooKeeper
# and the other brokers by name.
# The !job-name selector: the platform's init Jobs (e.g. bookie-bk-init) leave a Completed
# pod behind that carries the cluster label but is never Ready.
wait_platform_ready() {
  local label=${1:-after the chaos}
  echo "waiting up to 300s for the platform pods to be Ready again"
  if ! kubectl -n "$APP_NS" wait pod -l 'cluster=pulsar-asp,!job-name' \
      --for=condition=Ready --timeout=300s; then
    echo "ERROR: the platform did not recover $label"
    kubectl -n "$APP_NS" get pods
    return 1
  fi
  check_zookeeper_reachability "$label" || return 1
  check_brokers_addressable "$label" || return 1
}

# The chaos of a finished Workflow is over, but the Workflow object stays, and leftover
# chaos objects (rules that outlived their step) would poison whatever runs next.
drop_chaos() {
  kubectl -n "$CHAOS_NS" delete workflow asp-platform --ignore-not-found --wait=true --timeout=120s
  local left=unknown
  for _ in $(seq 1 30); do
    left=$(kubectl -n "$CHAOS_NS" get podchaos,networkchaos,stresschaos,iochaos \
        --no-headers 2>/dev/null | wc -l | tr -d ' ')
    [ "${left:-0}" -eq 0 ] && break
    sleep 2
  done
  echo "chaos objects left after cleanup: $left"
}
