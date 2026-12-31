#!/usr/bin/env bash
#
# Both baselines in one job: three exactly-once iterations, then three at-least-once
# iterations, against the same deployed cluster (the second phase numbers its iterations
# from 4, so all six logs and metrics survive side by side). Saves one cluster deployment
# and, on the concurrency-limited free plan, one job slot.
#
# Usage: run-baseline.sh <test-name> <chaos-mesh-config>
# Env:   REPO_PATH    repository root
set -u

REPO_PATH=${REPO_PATH:?REPO_PATH is required}
TEST_NAME=${1:?usage: run-baseline.sh <test-name> <chaos-mesh-config>}
CHAOS_CONFIG=${2:?usage: run-baseline.sh <test-name> <chaos-mesh-config>}
CHAOS_NS=chaos-mesh
APP_NS=pulsar-cluster

EO_MAIN=com.ascentsream.tests.kop.ExactlyOnceMessaging
ALO_MAIN=com.ascentsream.tests.kop.AtLeastOnceMessaging
EO_TOPIC=${EO_TOPIC:-transaction-1,transaction-2}
ALO_TOPIC=${ALO_TOPIC:-at-least-once}
EO_COUNT=${EO_COUNT:-1000}
ALO_COUNT=${ALO_COUNT:-50000}

MAIN_CLASS=$EO_MAIN TOPIC=$EO_TOPIC SEND_MSG_COUNT=$EO_COUNT ITERATIONS=3 \
  ITER_LOG_DIR=$REPO_PATH/iterations-eo \
  "$REPO_PATH/scripts/run-iterations.sh" "$TEST_NAME-eo" "$CHAOS_CONFIG"
eo_rc=$?
if [ "$eo_rc" -ne 0 ]; then
  echo "baseline-summary: eo=false alo=not-run"
  exit "$eo_rc"
fi

# a finished pod of that name blocks the next kubectl run; a finished Workflow would not
# run again on re-apply
kubectl -n "$CHAOS_NS" delete workflow asp-platform --ignore-not-found --wait=true --timeout=120s
kubectl -n "$APP_NS" delete pod chao-test --ignore-not-found --wait=true --timeout=120s

MAIN_CLASS=$ALO_MAIN TOPIC=$ALO_TOPIC SEND_MSG_COUNT=$ALO_COUNT ITERATIONS=3 START_AT=4 \
  ITER_LOG_DIR=$REPO_PATH/iterations-alo SKIP_HELPERS=1 \
  "$REPO_PATH/scripts/run-iterations.sh" "$TEST_NAME-alo" "$CHAOS_CONFIG"
alo_rc=$?
if [ "$alo_rc" -eq 0 ]; then
  echo "baseline-summary: eo=true alo=true"
  echo "all baseline phases passed"
else
  echo "baseline-summary: eo=true alo=false"
  exit "$alo_rc"
fi
