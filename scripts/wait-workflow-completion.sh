#!/usr/bin/env bash
BASE_DIR=$(cd $(dirname $0); pwd)
echo  $BASE_DIR

RUNNING_DIR=$BASE_DIR/running

export ASP_NAMESPACE=pulsar-cluster

check_pod_status() {
    pod_name=$1

    pod_exists=$(kubectl get pod $pod_name -n $ASP_NAMESPACE 2>/dev/null)

    if [ -z "$pod_exists" ]; then
        echo "Pod $pod_name not exit！"
        exit 1
    fi

    # A harness pod is Ready within ~30 s (its image is already in the kind node); the bound
    # only matters for a pod that never starts (ImagePullBackOff, unschedulable), and without it
    # the job polls until the runner's time limit cancels it.
    local timeout=${WAIT_READY_TIMEOUT:-600}
    local max_attempts=$((timeout / 5))
    local attempts=0

    while true; do
        POD_STATUS=$(kubectl get pod $pod_name -o jsonpath='{.status.phase}' -n $ASP_NAMESPACE)

        if [ "$POD_STATUS" = "Succeeded" ]; then
            break
        fi

        pod_ready=$(kubectl get pod $pod_name -o jsonpath='{.status.conditions[?(@.type=="Ready")].status}' -n $ASP_NAMESPACE)
        if [ "$pod_ready" == "True" ];  then
            break
        fi

        # the pod is created with restart=Never, so Failed is final: the log is all there is
        # to read, and the verdict below comes from it, never from the phase
        if [ "$POD_STATUS" = "Failed" ]; then
            break
        fi

        attempts=$((attempts + 1))
        if [ "$attempts" -gt "$max_attempts" ]; then
            echo "Pod $pod_name never became ready (phase $POD_STATUS after ${timeout} s), giving up"
            exit 1
        fi

        kubectl get pod  -n ${ASP_NAMESPACE} | grep "chao-test"
        sleep 5
    done
}

pod_name="chao-test"
check_pod_status $pod_name
kubectl -n $ASP_NAMESPACE logs -f $pod_name
RESULT=$(kubectl -n $ASP_NAMESPACE logs chao-test | grep "chao test result :")
echo $RESULT
VALUE=$(echo "$RESULT" | awk -F':' '{print tolower($NF)}' | xargs)
if [ "$VALUE" = "true." ]; then
    echo "success!"
elif [ "$VALUE" = "not applicable." ]; then
    # the harness says its lane has nothing to test on this platform: neither a pass nor a
    # failure. scripts/run-iterations.sh ends the job green on this code.
    echo "not applicable!"
    exit 3
else
    echo "fialed!"
    exit 1
fi
