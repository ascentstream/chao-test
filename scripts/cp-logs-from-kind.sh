#!/usr/bin/env bash
# Copy the test's data directory out of the kind node: the harness's client logs (data/logs)
# and its CSVs. They live on the node's disk under /kind/chao-test/data, which the test pod
# mounts at /data; the pod may be gone already, the directory is not.
#
# Usage: cp-logs-from-kind.sh <destination-dir>
# Environment:
#   ARTIFACT_MODE   "slim" for a green job: then the first-failure evidence is left out
BASE_DIR=$(cd "$(dirname "$0")" && pwd)
echo "$BASE_DIR"
ASP_NAMESPACE=pulsar-cluster

pod_name="chao-test"
node_dir=/kind/chao-test

node_name=$(kubectl -n "$ASP_NAMESPACE" get pod "$pod_name" -o wide | awk 'NR==2{print $7}')
# An empty name is no filter at all: `docker ps -f name=` would answer with every container.
if [ -z "$node_name" ]; then
    echo "cannot tell which kind node runs pod $pod_name (is it gone already?)"
    exit 1
fi
echo "Pod $pod_name deploys on node $node_name"

container_id=$(docker ps -aqf "name=$node_name")
if [ -z "$container_id" ]; then
    echo "cannot find the container of node $node_name"
    exit 1
fi
echo "container $node_name id is $container_id"

docker cp "$container_id:$node_dir/data/" "$1"

# The client logs scripts/first-failure-watch.sh put aside when the test first errored. They
# are at most as large as data/logs itself and only matter for a failure, so the slim bundle
# of a green job leaves them out.
if [ "${ARTIFACT_MODE:-full}" != "slim" ] \
    && docker exec "$container_id" test -d "$node_dir/evidence" 2>/dev/null; then
  docker cp "$container_id:$node_dir/evidence" "$1"
fi
