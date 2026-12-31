#!/usr/bin/env bash
BASE_DIR=$(cd $(dirname $0); pwd)
echo  $BASE_DIR
export ASP_NAMESPACE=pulsar-cluster
app_root_path=${APP_ROOT_PATH:-"/app/chao-test-1.0-SNAPSHOT"}
kafka_bootstrap_servers=${KAFKA_BOOTSTRAP_SERVERS:-"pulsar-asp-broker-headless:9092"}
send_msg_count=${SEND_MSG_COUNT:-"50000"}
max_waiting_time=${MAX_WAITING_TIME:-"600"}
topic_name=${TOPIC:-"at-least-once"}
topic_partition=${TOPIC_PARTITION:-"10"}
main_class=${MAIN_CLASS:-"com.ascentsream.tests.kop.AtLeastOnceMessaging"}
# extra JVM system properties for the test app, e.g. discriminating
# experiments: EXTRA_JVM_OPTS="-DCHAO_RETENTION_MINUTES=-1"
extra_jvm_opts=${EXTRA_JVM_OPTS:-""}
# consumer group; a multi-iteration job passes a fresh one per iteration
# (scripts/run-iterations.sh)
group_id=${GROUP_ID:-"group-1"}

spec='
{
  "metadata": {
    "labels": {
      "app": "chao-test"
    }
  },
  "spec": {
    "containers": [
      {
        "name": "chao-test",
        "image": "chao-test:latest",
        "imagePullPolicy": "Never",
        "command": ["/bin/sh", "-c", "cd {{app_root_path}}/bin && exec sh runserver.sh -Dkafka.bootstrap.servers={{kafka_bootstrap_servers}} -Dsend.msg.count={{send_msg_count}} -Dtopic={{topic_name}} -Dkafka.group.id={{group_id}} -Dmax.waiting.time={{max_waiting_time}} -Dtopic.partition={{topic_partition}} {{extra_jvm_opts}} {{main_class}}"],
       "volumeMounts": [
          {
            "name": "host-path",
            "mountPath": "/data"
          }
          ]
        }
      ],
     "volumes": [
           {
             "name": "host-path",
             "hostPath": {
             "path": "/kind/chao-test/data"
             }
           }
         ]
       }
  }'

replace_string() {
    original_string="$1"
    to_replace="$2"
    replace_with="$3"
    updated_string=$(echo "$original_string" | sed "s|${to_replace}|${replace_with}|g")
    echo "$updated_string"
}


spec=$(replace_string "$spec" "{{app_root_path}}" "$app_root_path")
spec=$(replace_string "$spec" "{{kafka_bootstrap_servers}}" "$kafka_bootstrap_servers")
spec=$(replace_string "$spec" "{{send_msg_count}}" "$send_msg_count")
spec=$(replace_string "$spec" "{{max_waiting_time}}" "$max_waiting_time")
spec=$(replace_string "$spec" "{{topic_partition}}" "$topic_partition")
spec=$(replace_string "$spec" "{{main_class}}" "$main_class")
spec=$(replace_string "$spec" "{{topic_name}}" "$topic_name")
spec=$(replace_string "$spec" "{{extra_jvm_opts}}" "$extra_jvm_opts")
spec=$(replace_string "$spec" "{{group_id}}" "$group_id")

# Stream bookie stdout continuously into workspace files: pod-kill DELETES pods
# (and their kubelet logs with them) - kubectl logs --previous only works for
# container restarts, so post-hoc collection loses the chaos-killed window that
# holds the fodder-death + mixed-log + compaction activity. A runner-side
# tail loop survives all pod churn.
# The bookie-stdout and force-GC helper loops only need to run once per deployed
# cluster: a multi-iteration job (run-iterations.sh) sets SKIP_HELPERS=1 for every
# iteration after the first.
if [ "${SKIP_HELPERS:-0}" != "1" ]; then
  BOOKIE_LOG_DIR="${BOOKIE_LOG_DIR:-$PWD/bookie-stdout}"
  mkdir -p "$BOOKIE_LOG_DIR"
  (
    while true; do
      for pod in $(kubectl -n ${ASP_NAMESPACE} get pods \
          -l "cluster=pulsar-asp,component=bookie,!job-name" -o name 2>/dev/null); do
        p=${pod#pod/}
        # --since slightly wider than the loop interval: duplicates at the seam
        # are fine, gaps are not
        kubectl -n ${ASP_NAMESPACE} logs "$p" --since=30s --timestamps \
          >> "$BOOKIE_LOG_DIR/$p.stdout.log" 2>/dev/null
      done
      sleep 25
    done
  ) &
  BOOKIE_LOG_PID=$!

  # Periodic force-GC on every bookie (PUT /api/v1/bookie/gc): the scheduled
  # minor rounds may fall in the wrong phase of the fodder lifecycle (before the
  # fodder's 1-minute retention expires, or after chaos kills the bookie) - a
  # forced evaluation every 60s, starting once the first fodder ledgers are
  # trim-eligible (~90s), guarantees compaction sees the mixed live/dead logs.
  # No-op where there is nothing to compact.
  (
    sleep 90
    while true; do
      for pod in $(kubectl -n ${ASP_NAMESPACE} get pods \
          -l "cluster=pulsar-asp,component=bookie,!job-name" -o name 2>/dev/null); do
        p=${pod#pod/}
        kubectl -n ${ASP_NAMESPACE} exec "$p" -- sh -c \
          'curl -s -m 3 -X PUT localhost:8000/api/v1/bookie/gc 2>/dev/null \
           || wget -q -O- --timeout=3 --method=PUT localhost:8000/api/v1/bookie/gc 2>/dev/null \
           || true' >/dev/null 2>&1
      done
      sleep 60
    done
  ) &
fi

echo "$spec"
kubectl -n ${ASP_NAMESPACE} run chao-test --image=chao-test:latest --restart=Never --overrides="$spec"
