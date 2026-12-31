#!/usr/bin/env bash
#
# Collect diagnostic artifacts (logs, optional heap dumps) from the
# pulsar-cluster namespace and bundle them into artifacts-<test>.zip.
#
# Usage:
#   collect-artifacts.sh <test-name> [with-heap-dump]
#
# Arguments:
#   test-name        - name of the matrix case, used in the output zip filename
#   with-heap-dump   - optional, "true" to also capture jmap heap dumps
#                      from broker pods (used by kop-test / kop-test-per-hour)
#
# Environment:
#   REPO_PATH        - repository root (to locate cp-logs-from-kind.sh)

set -u

TEST_NAME=${1:?usage: collect-artifacts.sh <test-name> [with-heap-dump]}
WITH_HEAP=${2:-false}
NAMESPACE=pulsar-cluster
CURRENT_DIR=$PWD

if [ -z "${REPO_PATH:-}" ]; then
  echo "REPO_PATH is not set; falling back to \$(pwd)/.."
  REPO_PATH="$(cd "$(dirname "$0")/.." && pwd)"
fi

echo "=== Collecting artifacts for test: $TEST_NAME (heap-dump: $WITH_HEAP, mode: ${ARTIFACT_MODE:-full}) ==="

rm -rf artifacts
mkdir -p artifacts/chao-test artifacts/pulsar

# 1. chao-test pod logs + anything cp-logs-from-kind.sh pulls out of kind
kubectl -n "$NAMESPACE" logs chao-test > "$CURRENT_DIR/artifacts/chao-test/chao-test.log" 2>&1 || true
if [ -x "$REPO_PATH/scripts/cp-logs-from-kind.sh" ]; then
  "$REPO_PATH/scripts/cp-logs-from-kind.sh" "$CURRENT_DIR/artifacts/chao-test" || true
fi

# roster history of the KoP brokers: every rebuild of the broker roster logs
# "Refresh kop brokers new cache ..." (KopEventManager). It is the direct
# hit/miss evidence of the #425 repro - a stale roster shows the last rebuild
# dropping a broker that is back - and a cheap health signal for every run.
while IFS= read -r pod; do
  [ -z "$pod" ] && continue
  pod_name=${pod#pod/}
  roster="$CURRENT_DIR/artifacts/pulsar/${pod_name}-kop-roster.txt"
  {
    # every rotation of the file log, oldest first: a busy broker rolls the
    # file mid-run and the startup rebuild would otherwise be lost. Lines are
    # self-sorting (they start with their timestamp) and deduplicated, so the
    # kubelet stdout fallback can add nothing but coverage.
    kubectl -n "$NAMESPACE" exec "$pod_name" -- sh -c \
      'for f in /pulsar/logs/pulsar-broker.log*; do
         case "$f" in *.gz) zcat "$f" 2>/dev/null ;; *) cat "$f" 2>/dev/null ;; esac
       done' 2>/dev/null || true
    # kubelet stdout as a fallback (rotated at ~10MB, so possibly partial)
    kubectl -n "$NAMESPACE" logs "$pod_name" --tail=200000 2>/dev/null || true
  } | grep -F "Refresh kop brokers new cache" | sort -u > "$roster"
  { echo "== kop roster history ($pod_name) =="; cat "$roster"; } > "$roster.new" && mv "$roster.new" "$roster"
  echo "  kop roster rebuilds ($pod_name): $(grep -c "Refresh kop brokers" "$roster" || true)"
done < <(kubectl -n "$NAMESPACE" get pods \
    -l "cluster=pulsar-asp,component=broker,!job-name" -o name 2>/dev/null)

# per-iteration harness logs of multi-iteration jobs (scripts/run-iterations.sh):
# the final iteration's log is chao-test.log above; the earlier ones live here.
# iter-N.first-failure.log ends in .log as well; iter-N.timing is the iteration's
# clock. A two-phase job (scripts/run-baseline.sh) writes iterations-eo/ and
# iterations-alo/ beside it.
for iterations_dir in "$REPO_PATH/iterations" "$REPO_PATH"/iterations-*; do
  [ -d "$iterations_dir" ] || continue
  target="$CURRENT_DIR/artifacts/chao-test/${iterations_dir##*/}"
  mkdir -p "$target"
  cp "$iterations_dir/"*.log "$iterations_dir/"*.timing "$target/" 2>/dev/null || true
done

# What this job tested and how each iteration went - in every bundle, green or not. A sample
# is only worth something next to the build it ran against, and the numbers of the green
# iterations are what a fix is measured against. The metrics get an archive of their own so
# that a sampling loop can keep them from every cycle without the logs.
TEST_NAME="$TEST_NAME" "$REPO_PATH/scripts/build-info.sh" "$CURRENT_DIR/artifacts/build-info.txt" || true
python3 "$REPO_PATH/scripts/extract_metrics.py" "$CURRENT_DIR/artifacts" || true
zip -q -r "metrics-${TEST_NAME}.zip" artifacts/metrics artifacts/build-info.txt

# SLIM MODE (green runs): the section above is all we keep — harness log with the
# verdict/recovery/redelivery report lines plus the client CSVs (small). Skipping
# the per-pod log/jstack sweeps keeps green-run artifacts at a few hundred KB while
# still making every run reviewable; failures always get the full forensic bundle.
# One exception: a bounded compaction evidence file from the bookies (effective
# compaction config + last compaction activity lines) so green runs can still
# prove the compaction test profile (bkidx jar, commit 50d3888) is engaged.
if [ "${ARTIFACT_MODE:-full}" == "slim" ]; then
  while IFS= read -r pod; do
    [ -z "$pod" ] && continue
    pod_name=${pod#pod/}
    out="$CURRENT_DIR/artifacts/pulsar/${pod_name}-compaction.txt"
    {
      echo "== effective compaction config ($pod_name) =="
      kubectl -n "$NAMESPACE" exec "$pod_name" -- sh -c \
        'grep -iE "compaction|gcWaitTime|entryLogSizeLimit" /pulsar/conf/bookkeeper.conf 2>/dev/null' \
        2>/dev/null || echo "(conf unavailable)"
      echo "== pod env delivery (PULSAR_PREFIX_* compaction/gc keys) =="
      # closes the delivery-chain blind spot: if a key is in the ConfigMap but not
      # here, envFrom is the culprit; if here but not in the conf, the apply script
      kubectl -n "$NAMESPACE" exec "$pod_name" -- sh -c \
        'env | grep -iE "PULSAR_PREFIX.*(compact|gcwait|entrylogsizelimit)" | sort' \
        2>/dev/null || echo "(env unavailable)"
      echo "== last compaction activity lines ($pod_name) =="
      # pod-side: bookie file logs (usually empty - bookies log to stdout)
      kubectl -n "$NAMESPACE" exec "$pod_name" -- sh -c \
        'grep -hiE "compact" /pulsar/logs/*.log* 2>/dev/null | tail -50' \
        2>/dev/null
      # runner-side: bookie stdout via kubelet (NOT inside the exec - the pod has
      # no kubectl binary; a kubectl-inside-exec is silently swallowed)
      kubectl -n "$NAMESPACE" logs "$pod_name" --tail=5000 2>/dev/null \
        | grep -iE "compact" | tail -50
      echo "== compaction activity (PREVIOUS container - the chaos-killed one holds \
the fodder-death window) ($pod_name) =="
      kubectl -n "$NAMESPACE" logs "$pod_name" --previous --tail=8000 2>/dev/null \
        | grep -iE "compact" | tail -80
    } > "$out" 2>&1 || true
  done < <(kubectl -n "$NAMESPACE" get pods \
            -l "cluster=pulsar-asp,component=bookie,!job-name" -o name 2>/dev/null)
  # runner-side streamed bookie stdout (survives pod-kill; run-chao-test.sh loop)
  if [ -d "$CURRENT_DIR/bookie-stdout" ]; then
    cp -R "$CURRENT_DIR/bookie-stdout" "$CURRENT_DIR/artifacts/pulsar/" 2>/dev/null || true
  fi
  # the first link of the delivery chain: the operator-generated conf ConfigMap
  # (custom keys enter here before envFrom delivers them to the pod)
  {
    echo "== bookie conf ConfigMaps (compaction/gc custom keys) =="
    for cm in $(kubectl -n "$NAMESPACE" get cm -o name 2>/dev/null | grep -i bookie); do
      echo "--- $cm ---"
      kubectl -n "$NAMESPACE" get "$cm" -o yaml 2>/dev/null \
        | grep -iE "compact|gcwait|entrylogsizelimit" | head -30
    done
  } > "$CURRENT_DIR/artifacts/pulsar/bookie-configmaps.txt" 2>&1 || true
  zip -r "artifacts-${TEST_NAME}.zip" artifacts/chao-test artifacts/pulsar \
      artifacts/metrics artifacts/build-info.txt >/dev/null
  echo "=== Built slim artifacts-${TEST_NAME}.zip + metrics-${TEST_NAME}.zip ==="
  exit 0
fi

# 2. Per-pod logs for broker / bookie / zookeeper via label selector
#    (resilient to replica count changes - was previously hardcoded to
#     broker-0/1, bookie-0/1/2, zookeeper-0/1/2)
LOG_FLAGS=""
if [ "$WITH_HEAP" == "true" ]; then
  # kop-test / per-hour use --since=0 to capture the full log buffer
  LOG_FLAGS="--since=0"
fi

for role in broker bookie zookeeper; do
  while IFS= read -r pod; do
    [ -z "$pod" ] && continue
    pod_name=${pod#pod/}
    echo "  logs: $pod_name"
    kubectl -n "$NAMESPACE" logs "$pod_name" $LOG_FLAGS \
      > "$CURRENT_DIR/artifacts/pulsar/$pod_name.log" 2>&1 || true
  done < <(kubectl -n "$NAMESPACE" get pods \
            -l "cluster=pulsar-asp,component=${role},!job-name" \
            -o name 2>/dev/null)
done

# 2b. file-appender logs from inside the pods: `kubectl logs` reads the kubelet
# stdout segment which kubelet rotates at ~10MB, so high-volume runs (DEBUG on)
# lose everything before the last rotation. The log4j2 files under /pulsar/logs
# keep the full window including rotated segments.
for role in broker bookie zookeeper; do
  while IFS= read -r pod; do
    [ -z "$pod" ] && continue
    pod_name=${pod#pod/}
    log_dir="$CURRENT_DIR/artifacts/pulsar/${pod_name}-files"
    mkdir -p "$log_dir"
    echo "  file logs: $pod_name"
    for f in $(kubectl -n "$NAMESPACE" exec "$pod_name" -- \
        sh -c 'ls /pulsar/logs/*.log* 2>/dev/null' 2>/dev/null); do
      kubectl -n "$NAMESPACE" exec "$pod_name" -- cat "$f" \
          > "$log_dir/$(basename "$f")" 2>/dev/null || true
    done
  done < <(kubectl -n "$NAMESPACE" get pods \
            -l "cluster=pulsar-asp,component=${role},!job-name" \
            -o name 2>/dev/null)
done

# 2c. thread dumps from broker pods: the definitive evidence for lock-wedge class
#     failures (a thread holding the transaction metadata/state lock forever shows
#     up here even when every log line is silent)
for role in broker bookie zookeeper; do
  while IFS= read -r pod; do
    [ -z "$pod" ] && continue
    pod_name=${pod#pod/}
    echo "  jstack: $pod_name"
    kubectl -n "$NAMESPACE" exec "$pod_name" -- sh -c \
      "jcmd 1 Thread.print 2>/dev/null || \$JAVA_HOME/bin/jcmd 1 Thread.print 2>/dev/null || true" \
      > "$CURRENT_DIR/artifacts/pulsar/${pod_name}-jstack.txt" 2>&1 || true
  done < <(kubectl -n "$NAMESPACE" get pods \
            -l "cluster=pulsar-asp,component=${role},!job-name" \
            -o name 2>/dev/null)
done

# 3. Optional heap dumps from broker pods (kop-test / per-hour)
if [ "$WITH_HEAP" == "true" ]; then
  while IFS= read -r pod; do
    [ -z "$pod" ] && continue
    pod_name=${pod#pod/}
    heap_path="/pulsar/heap-${pod_name}.bin"
    echo "  heap dump: $pod_name"
    kubectl -n "$NAMESPACE" exec "$pod_name" -- \
      jmap -dump:live,format=b,file="$heap_path" 1 || true
    kubectl cp "$NAMESPACE/${pod_name}:${heap_path}" \
      "$CURRENT_DIR/artifacts/pulsar/heap-${pod_name}.bin" || true
  done < <(kubectl -n "$NAMESPACE" get pods -l "cluster=pulsar-asp,component=broker" -o name 2>/dev/null)
fi

# 3b. A first assessment of the failure: scripts/triage.py recognises the signatures of the
#     failures that were already read (client-side defects, KoP wedges, a stale roster, a
#     lost head of a partition, stalled ledger writes, a platform that did not recover) and
#     writes triage.md with the lines each finding rests on.
python3 "$REPO_PATH/scripts/triage.py" "$CURRENT_DIR/artifacts" \
  || echo "triage failed; the bundle is complete without it"

# 4. Zip everything for upload-artifact
zip -r "artifacts-${TEST_NAME}.zip" artifacts >/dev/null
echo "=== Built artifacts-${TEST_NAME}.zip ==="
