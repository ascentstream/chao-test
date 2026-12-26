#!/usr/bin/env bash
#
# Write down what a job actually tested. A sample is only worth something together with the
# build it ran against: the chao-test commit, the harness image, and - per broker - the
# platform image and the SHA-256 of the KoP protocol handler nar inside it. The tag
# chao-test-latest is re-pushed whenever KoP changes, so the tag alone says nothing.
#
# Usage:
#   build-info.sh [<output-file>]        default: artifacts/build-info.txt
#                   The file is written and also printed.
#
# Environment:
#   CHAO_TEST_COMMIT   the commit the harness was built from. A pull request run checks out
#                      a merge commit, so the PR's head is the honest answer; CI passes it.
#   TEST_NAME          the matrix entry
#   GITHUB_*           the usual
set -u

OUT=${1:-artifacts/build-info.txt}
NAMESPACE=pulsar-cluster
BROKERS="cluster=pulsar-asp,component=broker,!job-name"

broker_image() {
  local image
  image=$(kubectl -n "$NAMESPACE" get pod "$1" \
    -o jsonpath='{.status.containerStatuses[?(@.name=="pulsar-broker")].imageID}' 2>/dev/null)
  [ -z "$image" ] && image=$(kubectl -n "$NAMESPACE" get pod "$1" \
    -o jsonpath='{.status.containerStatuses[0].imageID}' 2>/dev/null)
  echo "$1 image: ${image:-unavailable}"
}

# the nar the broker actually loaded: its path and content hash, read inside the pod
kop_nars() {
  local nars
  nars=$(kubectl -n "$NAMESPACE" exec "$1" -- sh -c \
    'cd /pulsar/protocols 2>/dev/null && sha256sum pulsar-protocol-handler-kafka*.nar' 2>/dev/null)
  if [ -z "$nars" ]; then
    echo "$1 kop nar sha256: unavailable (pod not running, or no nar under /pulsar/protocols)"
    return
  fi
  while IFS= read -r line; do
    echo "$1 kop nar sha256: $line"
  done <<< "$nars"
}

collect() {
  echo "chao_test_commit: ${CHAO_TEST_COMMIT:-unknown}"
  echo "github_run: ${GITHUB_RUN_ID:-} attempt: ${GITHUB_RUN_ATTEMPT:-} event: ${GITHUB_EVENT_NAME:-}"
  echo "test_name: ${TEST_NAME:-}"
  echo "collected_at_utc: $(date -u +%Y-%m-%dT%H:%M:%SZ)"
  echo "harness_image_id: $(docker image inspect chao-test:latest --format '{{.Id}}' 2>/dev/null || echo unknown)"
  while IFS= read -r pod; do
    [ -z "$pod" ] && continue
    pod_name=${pod#pod/}
    broker_image "$pod_name"
    kop_nars "$pod_name"
  done < <(kubectl -n "$NAMESPACE" get pods -l "$BROKERS" -o name 2>/dev/null)
}

info=$(collect)
mkdir -p "$(dirname "$OUT")"
printf '%s\n' "$info" > "$OUT"
printf '%s\n' "$info"
