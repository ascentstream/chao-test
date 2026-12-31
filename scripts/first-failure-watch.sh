#!/usr/bin/env bash
#
# Copy the harness's client logs aside the moment the test logs its first error.
#
# The client logs (kafka_client*.log) roll at 100 MiB and keep one rolled file. Once
# something fails, the DEBUG traffic of the minutes that follow pushes out the very window
# that shows how the failure began: in the overnight run of 2026-12-21 the decisive exception
# had rotated away by the time the 600 s budget ended. This watcher follows the test pod's
# output from the start, and on the first ERROR line of the harness's own test code copies
# data/logs on the kind node to chao-test/evidence/iter-N-first-failure/, where nothing
# rolls. That copy is collected with the full (failure) bundle only.
#
# Usage: first-failure-watch.sh <iteration>
#   Ends by itself when the pod's output ends (the test finished, or the pod was deleted).
#   Start it in the background right after the test pod is created.
set -u

ITERATION=${1:?usage: first-failure-watch.sh <iteration>}
APP_NS=pulsar-cluster
POD=chao-test
NODE_DIR=/kind/chao-test
# Every ERROR line of the harness's own test code. A main logs its errors under its own
# class, so every harness main is named here - the three newer lanes were not for their
# first day, and the first failure of none of them was ever snapshotted (a test in
# scripts/tests/test_shell.py reads the sources and names a main that goes missing).
# The retry noise of common.KafkaClientUtils (an admin client that cannot reach its
# bootstrap while a pod is down) is not a failure.
TRIGGER='\]\[ERROR\]\[com\.ascentsream\.tests\.kop\.(task\.|ExactlyOnceMessaging|AtLeastOnceMessaging|IdempotenceMessaging|ReplayConsumerMessaging|ConsumeProcessProduceMessaging|InterleavedProducersMessaging)'

# the pod was created a moment ago; its log is readable once the container has started
for _ in $(seq 1 60); do
  kubectl -n "$APP_NS" logs "$POD" >/dev/null 2>&1 && break
  sleep 3
done

trigger=$(kubectl -n "$APP_NS" logs -f "$POD" 2>/dev/null | grep -m1 -E "$TRIGGER")
[ -z "$trigger" ] && exit 0   # the test ended without an error line

node=$(kubectl -n "$APP_NS" get pod "$POD" -o jsonpath='{.spec.nodeName}' 2>/dev/null)
# An empty name is no filter at all: `docker ps -f name=` would answer with every container.
if [ -z "$node" ]; then
  echo "first-failure: cannot tell which kind node runs pod $POD (it may be gone); no snapshot"
  exit 1
fi
container=$(docker ps -aqf "name=$node")
if [ -z "$container" ]; then
  echo "first-failure: cannot find the kind node container of pod $POD (node '$node'); no snapshot"
  exit 1
fi
target="$NODE_DIR/evidence/iter-$ITERATION-first-failure"
if docker exec "$container" sh -c \
    "mkdir -p '$target' && cp -a '$NODE_DIR/data/logs/.' '$target/' && date -u +%Y-%m-%dT%H:%M:%SZ > '$target/SNAPSHOT_AT_UTC'"; then
  echo "first-failure: client logs of iteration $ITERATION copied to $target at $(date -u +%H:%M:%SZ), after the line:"
  echo "first-failure: ${trigger:0:300}"
else
  echo "first-failure: copying the client logs on the kind node failed"
  exit 1
fi
