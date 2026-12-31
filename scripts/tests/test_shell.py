"""Contract tests of the shell scripts, run against stub kubectl / docker / sleep binaries: what
a script must ask the cluster for, and what it must leave behind. The stubs refuse every call
they do not know (exit 99), so a script that starts relying on something untested fails here.
"""

import json
import os
import shutil
import subprocess
from pathlib import Path

import pytest

SCRIPTS = Path(__file__).resolve().parents[1]

KUBECTL = r"""#!/usr/bin/env bash
echo "kubectl $*" >> "$STUB_DIR/kube.log"
echo "kubectl $*" >> "$STUB_DIR/order.log"
case "$*" in
  "-n pulsar-cluster get pods"|"get pod -n pulsar-cluster")
    echo "pulsar-asp-broker-0   1/1   Running";;
  "-n pulsar-cluster get pods -l cluster=pulsar-asp,component=broker,!job-name -o name")
    if [ -f "$STUB_DIR/brokers-deleted" ]; then
      # the StatefulSet recreates the pods a moment after the delete: the first
      # STUB_BROKERS_ABSENT_LISTINGS listings after it find none
      echo listed >> "$STUB_DIR/brokers-deleted"
      later=$(( $(wc -l < "$STUB_DIR/brokers-deleted") - 2 ))
      [ "$later" -lt "${STUB_BROKERS_ABSENT_LISTINGS:-0}" ] && exit 0
    elif [ -n "${STUB_NO_BROKERS_BEFORE_DELETE:-}" ]; then
      exit 0
    fi
    printf 'pod/pulsar-asp-broker-0\npod/pulsar-asp-broker-1\n';;
  "-n pulsar-cluster get pod pulsar-asp-broker-0 -o jsonpath="*) echo "broker0@sha256:image0";;
  "-n pulsar-cluster get pod pulsar-asp-broker-1 -o jsonpath="*) echo "broker1@sha256:image1";;
  "-n pulsar-cluster exec pulsar-asp-broker-"*" -- bash -c "*broker-headless*)
    # the by-name check: the first STUB_NAME_UNRESOLVED_CHECKS of them find a name that is not there
    echo "kubectl $*" >> "$STUB_DIR/dns.log"
    earlier=$(( $(wc -l < "$STUB_DIR/dns.log") - 1 ))
    [ "$earlier" -ge "${STUB_NAME_UNRESOLVED_CHECKS:-0}" ] && exit 0
    exit 1;;
  "-n pulsar-cluster exec pulsar-asp-broker-0 -- bash -c"*) exit "${STUB_ZK_RC_0:-0}";;
  "-n pulsar-cluster exec pulsar-asp-broker-1 -- bash -c"*) exit "${STUB_ZK_RC_1:-0}";;
  "-n pulsar-cluster exec pulsar-asp-broker-0 -- sh -c "*)
    [ -n "${STUB_BROKER_0_DOWN:-}" ] && exit 1
    echo "sha0  /pulsar/protocols/pulsar-protocol-handler-kafka-4.0.15.0.nar";;
  "-n pulsar-cluster exec pulsar-asp-broker-1 -- sh -c "*)
    [ -n "${STUB_BROKER_1_DOWN:-}" ] && exit 1
    echo "sha1  /pulsar/protocols/pulsar-protocol-handler-kafka-4.0.15.0.nar";;
  "-n chaos-mesh delete workflow asp-platform"*) exit 0;;
  "-n chaos-mesh get podchaos,networkchaos,stresschaos,iochaos --no-headers") exit 0;;
  "-n pulsar-cluster delete pod -l cluster=pulsar-asp,component=broker")
    echo deleted > "$STUB_DIR/brokers-deleted"; exit 0;;
  "-n pulsar-cluster delete pod chao-test"*) exit 0;;
  "-n pulsar-cluster wait pod -l cluster=pulsar-asp,!job-name --for=condition=Ready --timeout=300s")
    exit "${STUB_WAIT_RC:-0}";;
  "-n chaos-mesh apply -f "*)
    echo "applied $(date +%s)" >> "$STUB_DIR/applied"
    echo "workflow.chaos-mesh.org/asp-platform created";;
  "-n chaos-mesh get workflow") echo "NAME           AGE";;
  "-n chaos-mesh get workflownode"*) echo "(no workflownodes)";;
  "-n chaos-mesh get workflow asp-platform -o jsonpath="*)
    echo "${STUB_CHAOS_TIMES:-2026-12-22T06:30:00Z 2026-12-22T06:31:30Z}";;
  "-n pulsar-cluster logs -f chao-test")
    [ -n "${STUB_POD_NEVER_STARTS:-}" ] && exit 1
    [ -n "${STUB_LOGS_HANG:-}" ] && exec /bin/sleep 30
    cat "$STUB_DIR/pod.log";;
  "-n pulsar-cluster logs chao-test")
    [ -n "${STUB_POD_NEVER_STARTS:-}" ] && exit 1
    cat "$STUB_DIR/pod.log";;
  "get pod chao-test -n pulsar-cluster")
    [ -z "${STUB_POD_GONE:-}" ] && printf 'NAME        READY  STATUS\nchao-test  0/1   Running\n';;
  "get pod chao-test -o jsonpath={.status.phase} -n pulsar-cluster")
    echo "${STUB_POD_PHASE:-Succeeded}";;
  "get pod chao-test -o jsonpath={.status.conditions"*" -n pulsar-cluster")
    echo "${STUB_POD_READY:-True}";;
  "-n pulsar-cluster get pod chao-test -o jsonpath="*)
    [ -z "${STUB_NODE_UNKNOWN:-}" ] && echo "kind-control-plane";;
  "-n pulsar-cluster get pod chao-test -o wide")
    printf 'NAME READY STATUS RESTARTS AGE IP NODE\n'
    printf 'chao-test 0/1 Completed 0 10m 10.244.0.36 %s\n' "${STUB_NODE_WIDE_NAME-kind-control-plane}";;
  *) [ -z "${STUB_PERMISSIVE:-}" ] || exit 0
     echo "stub kubectl: UNHANDLED: kubectl $*" >&2; exit 99;;
esac
"""

DOCKER = r"""#!/usr/bin/env bash
echo "docker $*" >> "$STUB_DIR/docker.log"
case "$*" in
  "image inspect chao-test:latest --format "*) echo "sha256:harness";;
  "ps -aqf name=kind-control-plane") [ -z "${STUB_NO_NODE:-}" ] && echo "nodecontainer";;
  "ps -aqf name="*) echo "stub docker: UNHANDLED: docker $*" >&2; exit 99;;
  "exec nodecontainer test -d /kind/chao-test/evidence") [ -z "${STUB_NO_EVIDENCE:-}" ];;
  "exec nodecontainer "*) echo "ok";;
  "cp nodecontainer:"*) ;;
  *) echo "stub docker: UNHANDLED: docker $*" >&2; exit 99;;
esac
"""

RUN_CHAO_TEST = r"""#!/usr/bin/env bash
# the stub of the harness launcher: counts its calls and leaves the pod's output behind
echo "run SKIP_HELPERS=$SKIP_HELPERS GROUP_ID=$GROUP_ID MAIN_CLASS=$MAIN_CLASS TOPIC=$TOPIC" >> "$STUB_DIR/calls.log"
echo "launch $MAIN_CLASS" >> "$STUB_DIR/order.log"
runs=$(wc -l < "$STUB_DIR/calls.log" | tr -d ' ')
if [ "${MAIN_CLASS:-}" = "com.ascentsream.tests.kop.ReplayConsumerMessaging" ]; then
  if [ -n "${STUB_REPLAY_FAIL:-}" ]; then
    echo "chao test result : false." > "$STUB_DIR/pod.log"
  else
    echo "chao test result : true." > "$STUB_DIR/pod.log"
  fi
elif [ -n "${STUB_NOT_APPLICABLE:-}" ]; then
  # a lane whose subject the platform does not provide: it ends at its first record
  printf '%s\n' "[2026-12-31 02:43:19,175][main][WARN][com.ascentsream.tests.kop.ConsumeProcessProduceMessaging:125]- not applicable: this platform does not commit offsets inside a transaction (The node does not support ADD_OFFSETS_TO_TXN); nothing of this lane was tested" \
    "[2026-12-31 02:43:19,176][main][INFO]- streams test end" \
    "[2026-12-31 02:43:19,177][main][INFO]- chao test result : not applicable." > "$STUB_DIR/pod.log"
elif [ "$runs" = "${STUB_FAIL_AT:-}" ]; then
  printf '%s\n' "[2026-12-22 06:38:40,000][main][INFO]- working" \
    "[2026-12-22 06:38:41,000][txn-send-worker][ERROR][com.ascentsream.tests.kop.task.ProducerTransactionTask:162]- send batch 465 error" \
    "[2026-12-22 06:38:47,500][main][INFO]- chao test result : false." > "$STUB_DIR/pod.log"
else
  echo "[2026-12-22 06:38:47,500][main][INFO]- chao test result : true." > "$STUB_DIR/pod.log"
fi
"""

WAIT = r"""#!/usr/bin/env bash
# the stub of wait-workflow-completion.sh: streams the pod's output, fails on a false verdict,
# and answers 3 for a lane that is not applicable on this platform
cat "$STUB_DIR/pod.log"
if grep -q "chao test result : not applicable" "$STUB_DIR/pod.log"; then exit 3; fi
grep -q "chao test result : true" "$STUB_DIR/pod.log"
"""


class Cluster:
    """A stub cluster: the stub commands first on PATH, a fake repository, and what they logged."""

    def __init__(self, root: Path, real_wait: bool = False) -> None:
        self.root = root
        self.bin = root / "bin"
        self.repo = root / "repo"
        (self.bin).mkdir()
        (self.repo / "scripts").mkdir(parents=True)
        (self.root / "work").mkdir()
        self.write_stub("kubectl", KUBECTL)
        self.write_stub("docker", DOCKER)
        self.write_stub(
            "sleep",
            '#!/usr/bin/env bash\necho "$@" >> "$STUB_DIR/sleep.log"\necho "sleep $*" >> "$STUB_DIR/order.log"\nexit 0\n',
        )
        self.write_stub("zip", ZIP)
        for name, body in (
            ("run-chao-test.sh", RUN_CHAO_TEST),
            ("wait-workflow-completion.sh", WAIT),
        ):
            (self.repo / "scripts" / name).write_text(body, encoding="utf-8")
            (self.repo / "scripts" / name).chmod(0o755)
        if real_wait:
            # the tests of the wait script itself run the real one
            self.copy_real("wait-workflow-completion.sh")
        self.copy_real("run-iterations.sh")
        self.copy_real("first-failure-watch.sh")
        self.copy_real("cp-logs-from-kind.sh")
        self.copy_real("cluster-state.sh")
        self.copy_real("run-durability.sh")
        self.copy_real("run-baseline.sh")
        for tool in (
            "build-info.sh",
            "extract_metrics.py",
            "triage.py",
            "signatures.py",
            "chaolib.py",
        ):
            shutil.copy(SCRIPTS / tool, self.repo / "scripts" / tool)

    def write_stub(self, name: str, body: str) -> None:
        (self.bin / name).write_text(body, encoding="utf-8")
        (self.bin / name).chmod(0o755)

    def copy_real(self, name: str) -> None:
        shutil.copy(SCRIPTS / name, self.repo / "scripts" / name)

    def run(self, script: str, *args: str, **env: str) -> subprocess.CompletedProcess:
        environment = {
            **os.environ,
            "PATH": f"{self.bin}:{os.environ['PATH']}",
            "STUB_DIR": str(self.root),
            "REPO_PATH": str(self.repo),
            "MAIN_CLASS": "stub.Main",
            **env,
        }
        return subprocess.run(
            ["bash", str(SCRIPTS / script), *args],
            cwd=self.root / "work",
            env=environment,
            capture_output=True,
            text=True,
            timeout=120,
            check=False,
        )

    def set_pod_log(self, lines: list) -> None:
        """What `kubectl logs chao-test` will answer from now on."""
        (self.root / "pod.log").write_text("\n".join(lines) + "\n", encoding="utf-8")

    def logged(self, name: str) -> list[str]:
        path = self.root / name
        return path.read_text(encoding="utf-8").splitlines() if path.is_file() else []

    def count(self, name: str, call: str) -> int:
        return sum(call in line for line in self.logged(name))


@pytest.fixture
def cluster(tmp_path) -> Cluster:
    return Cluster(tmp_path)


FAILING_POD_LOG = [
    "[2026-12-22 06:38:40,000][main][INFO]- working",
    (
        "[2026-12-22 06:38:41,000][txn-send-worker][ERROR]"
        "[com.ascentsream.tests.kop.task.ProducerTransactionTask:162]- send batch 465 error"
    ),
    "[2026-12-22 06:38:47,500][main][INFO]- chao test result : false.",
]

ZIP = """#!/usr/bin/env bash
# the stub of zip: notes the archive and its content, and creates the archive
echo "zip $*" >> "$STUB_DIR/zip.log"
for arg in "$@"; do
  case "$arg" in
    -*) ;;
    *) : > "$arg"; break;;
  esac
done
"""

GREEN_POD_LOG = ["[2026-12-22 06:38:47,500][main][INFO]- chao test result : true."]


class TestBuildInfo:
    @pytest.mark.integration
    def test_it_names_the_commit_and_every_brokers_image_and_nar(
        self, cluster: Cluster
    ) -> None:
        done = cluster.run(
            "build-info.sh",
            "out/build-info.txt",
            CHAO_TEST_COMMIT="abc123",
            TEST_NAME="eo-mix",
        )

        assert done.returncode == 0
        written = (cluster.root / "work/out/build-info.txt").read_text(encoding="utf-8")
        assert written == done.stdout
        lines = written.splitlines()
        assert "chao_test_commit: abc123" in lines
        assert "test_name: eo-mix" in lines
        assert "harness_image_id: sha256:harness" in lines
        assert "pulsar-asp-broker-0 image: broker0@sha256:image0" in lines
        assert "pulsar-asp-broker-1 image: broker1@sha256:image1" in lines
        nar = "pulsar-protocol-handler-kafka-4.0.15.0.nar"
        assert (
            f"pulsar-asp-broker-0 kop nar sha256: sha0  /pulsar/protocols/{nar}"
            in lines
        )
        assert (
            f"pulsar-asp-broker-1 kop nar sha256: sha1  /pulsar/protocols/{nar}"
            in lines
        )

    @pytest.mark.integration
    def test_a_broker_that_is_down_is_said_to_be_unavailable(
        self, cluster: Cluster
    ) -> None:
        done = cluster.run("build-info.sh", "b.txt", STUB_BROKER_1_DOWN="1")

        assert done.returncode == 0, "one unreachable broker must not lose the rest"
        assert "pulsar-asp-broker-1 kop nar sha256: unavailable" in done.stdout
        assert "pulsar-asp-broker-0 kop nar sha256: sha0" in done.stdout


class TestFirstFailureWatch:
    @pytest.mark.integration
    def test_it_copies_the_client_logs_once_the_harness_errors(
        self, cluster: Cluster
    ) -> None:
        cluster.set_pod_log(FAILING_POD_LOG)
        done = cluster.run("first-failure-watch.sh", "2")

        assert done.returncode == 0, done.stderr
        [command] = [
            line
            for line in cluster.logged("docker.log")
            if "exec nodecontainer" in line
        ]
        for part in (
            "exec nodecontainer sh -c",
            "mkdir -p",
            "/kind/chao-test/evidence/iter-2-first-failure",
            "cp -a",
            "/kind/chao-test/data/logs/.",
            "SNAPSHOT_AT_UTC",
        ):
            assert part in command, part
        assert "first-failure: client logs of iteration 2 copied" in done.stdout
        assert (
            "send batch 465 error" in done.stdout
        ), "it repeats the line that triggered it"

    @pytest.mark.integration
    def test_the_retry_noise_of_the_admin_client_is_not_a_failure(
        self, cluster: Cluster
    ) -> None:
        (cluster.root / "pod.log").write_text(
            "[2026-12-22 06:38:40,000][main][ERROR]"
            "[com.ascentsream.tests.kop.common.KafkaClientUtils:138]- new adminClient error\n",
            encoding="utf-8",
        )

        done = cluster.run("first-failure-watch.sh", "1")

        assert done.returncode == 0
        assert cluster.logged("docker.log") == []

    @pytest.mark.integration
    def test_it_ends_quietly_when_the_test_ends_without_an_error(
        self, cluster: Cluster
    ) -> None:
        (cluster.root / "pod.log").write_text(
            "\n".join(GREEN_POD_LOG) + "\n", encoding="utf-8"
        )

        done = cluster.run("first-failure-watch.sh", "1")

        assert (done.returncode, done.stdout) == (0, "")
        assert cluster.logged("docker.log") == []

    @pytest.mark.integration
    def test_a_missing_kind_node_is_reported_not_ignored(
        self, cluster: Cluster
    ) -> None:
        cluster.set_pod_log(FAILING_POD_LOG)
        done = cluster.run("first-failure-watch.sh", "1", STUB_NO_NODE="1")

        assert done.returncode == 1
        assert "cannot find the kind node container" in done.stdout

    @pytest.mark.integration
    @pytest.mark.parametrize(
        "harness",
        [
            "InterleavedProducersMessaging",
            "ConsumeProcessProduceMessaging",
            "ReplayConsumerMessaging",
        ],
    )
    def test_an_error_of_a_newer_harness_triggers_the_snapshot_too(
        self, cluster: Cluster, harness: str
    ) -> None:
        # 2026-12-24: the lanes added on 2026-12-22 log their errors under classes the
        # trigger did not name, so the first failure of none of them was ever snapshotted
        (cluster.root / "pod.log").write_text(
            "[2026-12-23 12:10:04,583][main][ERROR][com.ascentsream.tests.kop."
            + harness
            + ":240]- commit of one record timed out, outcome unknown, skip it\n",
            encoding="utf-8",
        )

        done = cluster.run("first-failure-watch.sh", "1")

        assert done.returncode == 0, done.stderr
        assert "first-failure: client logs of iteration 1 copied" in done.stdout
        assert "commit of one record timed out" in done.stdout

    @pytest.mark.unit
    def test_the_trigger_names_every_harness_main(self) -> None:
        # a main logs its errors under its own class: one that is not named in the trigger
        # fails without a snapshot, the way the three newer lanes did for their first day
        sources = SCRIPTS.parent / "src/main/java/com/ascentsream/tests/kop"
        mains = sorted(
            path.stem
            for path in sources.glob("*.java")
            if "public static void main(" in path.read_text(encoding="utf-8")
        )
        trigger = next(
            line
            for line in (SCRIPTS / "first-failure-watch.sh")
            .read_text(encoding="utf-8")
            .splitlines()
            if line.startswith("TRIGGER=")
        )

        missing = [name for name in mains if name not in trigger]

        assert (
            missing == []
        ), f"harness mains whose errors would not trigger the snapshot: {missing}"


@pytest.fixture
def waiting(tmp_path) -> Cluster:
    """A cluster whose wait script is the real one, with a pod that ended green."""
    cluster = Cluster(tmp_path, real_wait=True)
    cluster.set_pod_log(
        ["[2026-12-24 16:23:49,964][main][INFO]- chao test result : true."]
    )
    return cluster


class TestWaitForTheHarness:
    """scripts/wait-workflow-completion.sh against the real script.

    It is the only thing that ends a test job: it waits for the harness pod, then
    reads the verdict from the pod's log. Until 2026-12-24 it knew two ways for a pod
    to be done (Succeeded, Ready) and waited forever for anything else. On
    2026-12-24 the harness died at start-up, the pod went to Failed, and the job
    polled a dead pod for 50 minutes until the runner's time limit cancelled it.
    """

    @pytest.mark.integration
    def test_a_harness_that_died_at_start_ends_the_job_red(
        self, waiting: Cluster
    ) -> None:
        # the 2026-12-24 shape: the pod is Failed and its log has no verdict line
        waiting.set_pod_log(
            ["[2026-12-24 16:23:49,964][main][ERROR]- test aborted by unexpected error"]
        )

        done = waiting.run(
            "wait-workflow-completion.sh",
            STUB_POD_PHASE="Failed",
            STUB_POD_READY="False",
        )

        assert done.returncode == 1
        assert waiting.count("sleep.log", "") <= 1, "no polling of a pod that is done"

    @pytest.mark.integration
    def test_a_pod_that_never_starts_is_given_up_with_a_reason(
        self, waiting: Cluster
    ) -> None:
        # ImagePullBackOff, a node that never schedules it: Pending for good
        done = waiting.run(
            "wait-workflow-completion.sh",
            STUB_POD_PHASE="Pending",
            STUB_POD_READY="False",
        )

        assert done.returncode != 0
        assert (
            waiting.count("sleep.log", "") <= 600
        ), "it does not wait for the job limit"
        assert "never became ready" in done.stdout

    @pytest.mark.integration
    def test_the_wait_for_readiness_is_bounded_by_WAIT_READY_TIMEOUT(
        self, waiting: Cluster
    ) -> None:
        # 20 s of 5 s polls: four sleeps, then the reason; the verdict in the log is never read
        done = waiting.run(
            "wait-workflow-completion.sh",
            STUB_POD_PHASE="Pending",
            STUB_POD_READY="False",
            WAIT_READY_TIMEOUT="20",
        )

        assert done.returncode != 0
        assert waiting.count("sleep.log", "") == 4
        assert "never became ready" in done.stdout
        assert "success!" not in done.stdout

    @pytest.mark.integration
    def test_a_pod_that_becomes_ready_is_followed(self, waiting: Cluster) -> None:
        done = waiting.run("wait-workflow-completion.sh", STUB_POD_PHASE="Running")

        assert done.returncode == 0
        assert waiting.count("sleep.log", "") == 0

    @pytest.mark.integration
    def test_a_succeeded_pod_is_judged_by_its_log(self, waiting: Cluster) -> None:
        done = waiting.run("wait-workflow-completion.sh")

        assert done.returncode == 0
        assert "success!" in done.stdout

    @pytest.mark.integration
    def test_a_pod_without_a_verdict_line_is_not_a_success(
        self, waiting: Cluster
    ) -> None:
        # Succeeded, yet the log says nothing: a verdict must be read, not assumed
        waiting.set_pod_log(["[2026-12-24 16:23:49,964][main][INFO]- working"])

        done = waiting.run("wait-workflow-completion.sh")

        assert done.returncode != 0

    @pytest.mark.integration
    def test_a_lane_with_nothing_to_test_here_is_neither_a_pass_nor_a_failure(
        self, waiting: Cluster
    ) -> None:
        # 2026-12-31: the platform's Kafka handler stopped committing offsets inside a
        # transaction; the streams lane says so instead of failing record by record
        waiting.set_pod_log(
            [
                "[2026-12-31 02:43:19,177][main][INFO]- chao test result : not applicable."
            ]
        )

        done = waiting.run("wait-workflow-completion.sh")

        assert done.returncode == 3
        assert "not applicable" in done.stdout
        assert "fialed!" not in done.stdout and "success!" not in done.stdout


def iterations(cluster: Cluster) -> Path:
    return cluster.repo / "iterations"


class TestRunIterations:
    @pytest.mark.integration
    def test_three_green_iterations(self, cluster: Cluster) -> None:
        done = cluster.run("run-iterations.sh", "t1", "deploy/x.yaml", ITERATIONS="3")

        assert done.returncode == 0, done.stderr
        assert "iteration-summary: iter-1=true iter-2=true iter-3=true" in done.stdout
        calls = cluster.logged("calls.log")
        assert [call.split()[1] for call in calls] == [
            "SKIP_HELPERS=0",
            "SKIP_HELPERS=1",
            "SKIP_HELPERS=1",
        ], "the helper loops run in the first iteration only"
        assert [call.split()[2] for call in calls] == [
            "GROUP_ID=group-1",
            "GROUP_ID=group-2",
            "GROUP_ID=group-3",
        ], "a fresh consumer group per iteration"
        assert cluster.count("kube.log", "delete workflow asp-platform") == 2
        assert cluster.count("kube.log", "delete pod chao-test") == 2
        assert (
            cluster.count(
                "kube.log",
                "wait pod -l cluster=pulsar-asp,!job-name --for=condition=Ready",
            )
            == 2
        )
        assert all((iterations(cluster) / f"iter-{n}.log").is_file() for n in (1, 2, 3))

    @pytest.mark.integration
    def test_it_fails_fast_on_the_first_red_iteration(self, cluster: Cluster) -> None:
        done = cluster.run(
            "run-iterations.sh", "t2", "deploy/x.yaml", ITERATIONS="3", STUB_FAIL_AT="2"
        )

        assert done.returncode == 1
        assert "iteration-summary: iter-1=true iter-2=false" in done.stdout
        assert len(cluster.logged("calls.log")) == 2, "no third harness run"
        assert not (iterations(cluster) / "iter-3.log").exists()
        assert (
            cluster.count("kube.log", "delete pod chao-test") == 1
        ), "the failing iteration's pod is left for the forensic collection"
        assert "result : false" in (iterations(cluster) / "iter-2.log").read_text(
            encoding="utf-8"
        )

    @pytest.mark.integration
    def test_a_single_iteration_cleans_up_nothing(self, cluster: Cluster) -> None:
        done = cluster.run("run-iterations.sh", "t3", "deploy/x.yaml")

        assert done.returncode == 0
        assert cluster.count("kube.log", "delete") == 0
        assert cluster.count("kube.log", "wait pod") == 0
        assert "GROUP_ID=group-1" in cluster.logged("calls.log")[0].split()

    @pytest.mark.integration
    def test_a_platform_that_does_not_recover_stops_the_job_with_its_own_exit_code(
        self, cluster: Cluster
    ) -> None:
        done = cluster.run(
            "run-iterations.sh", "t4", "deploy/x.yaml", ITERATIONS="3", STUB_WAIT_RC="1"
        )

        assert done.returncode == 2
        assert "did not recover" in done.stdout
        assert "iteration-summary: iter-1=true iter-2=not-run" in done.stdout
        assert len(cluster.logged("calls.log")) == 1

    @pytest.mark.integration
    def test_a_broker_cut_off_from_zookeeper_stops_the_job(
        self, cluster: Cluster
    ) -> None:
        done = cluster.run(
            "run-iterations.sh", "t5", "deploy/x.yaml", ITERATIONS="3", STUB_ZK_RC_1="1"
        )

        assert done.returncode == 2
        assert (
            "pulsar-asp-broker-1 cannot open a TCP connection to ZooKeeper"
            in done.stdout
        )
        assert len(cluster.logged("calls.log")) == 1

    @pytest.mark.integration
    def test_a_lane_that_is_not_applicable_ends_the_job_green_at_once(
        self, cluster: Cluster
    ) -> None:
        # 2026-12-31: on a platform that does not commit offsets inside a transaction the
        # streams lane failed record by record for eleven minutes, in each of its iterations
        done = cluster.run(
            "run-iterations.sh",
            "t-na",
            "deploy/x.yaml",
            ITERATIONS="3",
            STUB_NOT_APPLICABLE="1",
        )

        assert done.returncode == 0, done.stderr
        assert "iteration-summary: iter-1=not-applicable" in done.stdout
        assert "iteration 1 NOT APPLICABLE - stopping here" in done.stdout
        assert (
            len(cluster.logged("calls.log")) == 1
        ), "the platform will not change meanwhile"
        assert cluster.count("kube.log", "delete pod chao-test") == 0
        assert "not applicable" in (iterations(cluster) / "iter-1.log").read_text(
            encoding="utf-8"
        )


class TestRunIterationsEvidence:
    """What each iteration leaves behind for the metrics and the first-failure snapshot."""

    @pytest.mark.integration
    def test_every_iteration_writes_its_timing(self, cluster: Cluster) -> None:
        cluster.run("run-iterations.sh", "t6", "deploy/x.yaml", ITERATIONS="2")

        timing = dict(
            line.split("=", 1)
            for line in (iterations(cluster) / "iter-2.timing")
            .read_text(encoding="utf-8")
            .splitlines()
        )
        assert timing["iteration"] == "2"
        assert timing["chaos_start_time"] == "2026-12-22T06:30:00Z"
        assert timing["chaos_finish_time"] == "2026-12-22T06:31:30Z"
        stamps = [
            int(timing[key])
            for key in ("iteration_start", "pod_created", "chaos_applied", "test_done")
        ]
        assert stamps == sorted(stamps), "the iteration's own clock runs forward"
        assert (iterations(cluster) / "iter-1.timing").is_file()

    @pytest.mark.integration
    def test_the_chaos_times_are_read_before_the_workflow_is_deleted(
        self, cluster: Cluster
    ) -> None:
        cluster.run("run-iterations.sh", "t7", "deploy/x.yaml", ITERATIONS="2")

        calls = cluster.logged("kube.log")
        lookups = [
            n
            for n, call in enumerate(calls)
            if "get workflow asp-platform -o jsonpath" in call
        ]
        assert len(lookups) == 2, "the start and finish of every iteration's chaos"
        for lookup in lookups:
            # read while this iteration's Workflow still exists: the latest cluster call
            # before the lookup must be the apply, not a cleanup of an earlier workflow
            earlier = [
                call
                for call in calls[:lookup]
                if "apply -f" in call or "delete workflow asp-platform" in call
            ]
            assert earlier, "the lookup follows the iteration's own apply"
            assert "apply -f" in earlier[-1], earlier[-1]

    @pytest.mark.integration
    def test_the_watcher_follows_every_iteration_and_ends_with_it(
        self, cluster: Cluster
    ) -> None:
        done = cluster.run("run-iterations.sh", "t8", "deploy/x.yaml", ITERATIONS="2")

        assert done.returncode == 0, done.stderr
        assert cluster.count("kube.log", "logs -f chao-test") == 2
        assert (iterations(cluster) / "iter-1.first-failure.log").is_file()
        assert (iterations(cluster) / "iter-2.first-failure.log").is_file()
        assert cluster.logged("docker.log") == [], "a green iteration copies nothing"

    @pytest.mark.integration
    def test_a_failing_iteration_gets_its_client_logs_put_aside(
        self, cluster: Cluster
    ) -> None:
        cluster.run(
            "run-iterations.sh", "t9", "deploy/x.yaml", ITERATIONS="2", STUB_FAIL_AT="2"
        )

        [command] = [
            line
            for line in cluster.logged("docker.log")
            if "exec nodecontainer" in line
        ]
        assert "/kind/chao-test/evidence/iter-2-first-failure" in command
        assert "client logs of iteration 2 copied" in (
            iterations(cluster) / "iter-2.first-failure.log"
        ).read_text(encoding="utf-8")


def copies(cluster: Cluster) -> list[str]:
    return [
        line.split(" cp ", 1)[1]
        for line in cluster.logged("docker.log")
        if " cp " in line
    ]


class TestCopyLogs:
    @pytest.mark.integration
    def test_a_failure_bundle_takes_the_first_failure_evidence_along(
        self, cluster: Cluster
    ) -> None:
        done = cluster.run("cp-logs-from-kind.sh", "out", ARTIFACT_MODE="full")

        assert done.returncode == 0, done.stderr
        assert "nodecontainer:/kind/chao-test/data/ out" in copies(cluster)
        assert "nodecontainer:/kind/chao-test/evidence out" in copies(cluster)

    @pytest.mark.integration
    def test_a_green_bundle_leaves_the_evidence_out(self, cluster: Cluster) -> None:
        cluster.run("cp-logs-from-kind.sh", "out", ARTIFACT_MODE="slim")

        assert copies(cluster) == ["nodecontainer:/kind/chao-test/data/ out"]

    @pytest.mark.integration
    def test_nothing_more_is_copied_when_nothing_was_put_aside(
        self, cluster: Cluster
    ) -> None:
        cluster.run("cp-logs-from-kind.sh", "out", STUB_NO_EVIDENCE="1")

        assert copies(cluster) == ["nodecontainer:/kind/chao-test/data/ out"]


RED_ITERATION_LOG = (
    "[2026-12-22 06:38:00,123][main][INFO]- start\n"
    "[2026-12-22 06:38:41,000][txn-send-worker][ERROR]"
    "[com.ascentsream.tests.kop.task.ProducerTransactionTask:162]- send batch 465 error\n"
    "java.util.concurrent.ExecutionException: org.apache.kafka.common.errors.TimeoutException: "
    "Expiring 1 record(s) for transaction-1-9:6395 ms has passed since batch creation\n"
    "[2026-12-22 06:38:48,000][main][ERROR][com.ascentsream.tests.kop.ExactlyOnceMessaging:261]- "
    "producer wedge: accounted 1630/2000 messages (sent 1630 + skipped 0) - a recovery failure\n"
    "[2026-12-22 06:38:49,500][main][INFO]- chao test result : false.\n"
)


def collected(cluster: Cluster, **env: str) -> subprocess.CompletedProcess:
    """Run collect-artifacts.sh on a job that left one red iteration behind."""
    runs = cluster.repo / "iterations"
    runs.mkdir()
    (runs / "iter-1.log").write_text(RED_ITERATION_LOG, encoding="utf-8")
    (runs / "iter-1.timing").write_text(
        "iteration=1\nchaos_applied=1\n", encoding="utf-8"
    )
    (runs / "iter-1.first-failure.log").write_text("copied\n", encoding="utf-8")
    cluster.set_pod_log(RED_ITERATION_LOG.splitlines())
    (cluster.root / "pod.log").write_text(RED_ITERATION_LOG, encoding="utf-8")
    return cluster.run(
        "collect-artifacts.sh", "eo-x", CHAO_TEST_COMMIT="deadbeef", **env
    )


def artifact(cluster: Cluster, path: str) -> Path:
    return cluster.root / "work/artifacts" / path


class TestCollectArtifacts:
    @pytest.mark.integration
    def test_a_red_job_leaves_metrics_build_info_and_a_triage(
        self, cluster: Cluster
    ) -> None:
        done = collected(cluster, STUB_PERMISSIVE="1")

        assert done.returncode == 0, done.stderr
        build_info = artifact(cluster, "build-info.txt").read_text(encoding="utf-8")
        assert "chao_test_commit: deadbeef" in build_info
        assert "pulsar-asp-broker-0 kop nar sha256: sha0" in build_info
        metrics = json.loads(
            artifact(cluster, "metrics/iter-1.json").read_text(encoding="utf-8")
        )
        assert (metrics["verdict"], metrics["send_failures"]) == (False, 1)
        assert metrics["chaos_applied_s"] == 1
        triage_text = artifact(cluster, "triage.md").read_text(encoding="utf-8")
        assert "First assessment: kop-suspect" in triage_text
        for kept in ("iter-1.log", "iter-1.timing", "iter-1.first-failure.log"):
            assert artifact(cluster, "chao-test/iterations/" + kept).is_file()
        packed = cluster.logged("zip.log")
        # the full bundle is the whole artifacts directory, triage.md included
        assert "zip -r artifacts-eo-x.zip artifacts" in packed
        assert (
            "zip -q -r metrics-eo-x.zip artifacts/metrics artifacts/build-info.txt"
            in packed
        )

    @pytest.mark.integration
    def test_a_green_job_stays_slim_but_keeps_metrics_and_build_info(
        self, cluster: Cluster
    ) -> None:
        done = collected(cluster, STUB_PERMISSIVE="1", ARTIFACT_MODE="slim")

        assert done.returncode == 0, done.stderr
        assert artifact(cluster, "build-info.txt").is_file()
        assert artifact(cluster, "metrics/iterations.tsv").is_file()
        assert not artifact(
            cluster, "triage.md"
        ).exists(), "nothing to triage in a green job"
        slim = [
            line for line in cluster.logged("zip.log") if "artifacts-eo-x.zip" in line
        ]
        [slim] = slim
        assert "artifacts/pulsar/pulsar-asp-broker-0-jstack.txt" not in slim
        assert "artifacts/metrics" in slim and "artifacts/build-info.txt" in slim


class TestSecondRead:
    """What a second read of the scripts found."""

    @pytest.mark.integration
    def test_a_watcher_still_busy_at_the_end_is_given_time_to_finish(
        self, cluster: Cluster
    ) -> None:
        # The harness's first error can come with its last line: the watcher then starts its
        # copy just as the iteration ends, and killing it at once would cut the copy short.
        done = cluster.run(
            "run-iterations.sh", "r1", "deploy/x.yaml", STUB_LOGS_HANG="1"
        )

        assert done.returncode == 0, done.stderr
        assert (
            len(cluster.logged("sleep.log")) == 11
        ), "one sleep before the chaos, then ten of waiting for the watcher"

    @pytest.mark.integration
    def test_a_watcher_that_already_ended_is_not_waited_for(
        self, cluster: Cluster
    ) -> None:
        cluster.run("run-iterations.sh", "r2", "deploy/x.yaml")

        assert len(cluster.logged("sleep.log")) == 1

    @pytest.mark.integration
    def test_an_unknown_node_never_matches_just_any_container(
        self, cluster: Cluster
    ) -> None:
        cluster.set_pod_log(FAILING_POD_LOG)

        done = cluster.run("first-failure-watch.sh", "1", STUB_NODE_UNKNOWN="1")

        assert done.returncode == 1
        assert "cannot tell which kind node" in done.stdout
        assert (
            cluster.logged("docker.log") == []
        ), "no container lookup with an empty name"

    @pytest.mark.integration
    def test_the_log_copy_refuses_an_unknown_node_too(self, cluster: Cluster) -> None:
        done = cluster.run("cp-logs-from-kind.sh", "out", STUB_NODE_WIDE_NAME="")

        assert done.returncode == 1
        assert "cannot tell which kind node" in done.stdout
        assert cluster.logged("docker.log") == []


def calls_of(cluster: Cluster, main_class: str) -> list:
    return [
        line
        for line in cluster.logged("calls.log")
        if f"MAIN_CLASS={main_class}" in line
    ]


class TestRunDurability:
    def test_green_produce_then_cold_restart_then_green_replay(
        self, cluster: Cluster
    ) -> None:
        done = cluster.run(
            "run-durability.sh", "eo-chaos-durability", "deploy/chaos-mesh/x.yaml"
        )

        assert done.returncode == 0, done.stderr
        assert "durability-summary: produce=true replay=true" in done.stdout
        # the brokers were restarted between the phases, after the chaos was dropped
        kube = cluster.logged("kube.log")
        restart = next(
            i
            for i, call in enumerate(kube)
            if "delete pod -l cluster=pulsar-asp,component=broker" in call
        )
        assert any("delete workflow asp-platform" in call for call in kube[:restart])
        assert any(
            "wait pod -l cluster=pulsar-asp,!job-name" in call
            for call in kube[restart:]
        )
        # phase 2 runs the replay main with its own group, after the produce phase
        [replay] = calls_of(
            cluster, "com.ascentsream.tests.kop.ReplayConsumerMessaging"
        )
        assert "GROUP_ID=group-replay" in replay
        assert calls_of(cluster, "stub.Main"), "phase 1 ran the job's own main class"
        assert cluster.logged("calls.log").index(replay) > 0
        runs = cluster.repo / "iterations"
        assert (runs / "iter-1.log").is_file() and (runs / "iter-2.log").is_file()
        assert (runs / "iter-1.timing").is_file() and (runs / "iter-2.timing").is_file()
        assert "chao test result : true" in (runs / "iter-1.log").read_text(
            encoding="utf-8"
        )

    def test_a_red_produce_phase_leaves_the_cluster_for_the_forensics(
        self, cluster: Cluster
    ) -> None:
        done = cluster.run(
            "run-durability.sh",
            "eo-chaos-durability",
            "deploy/x.yaml",
            STUB_FAIL_AT="1",
        )

        assert done.returncode == 1
        assert "durability-summary: produce=false replay=not-run" in done.stdout
        assert (
            calls_of(cluster, "com.ascentsream.tests.kop.ReplayConsumerMessaging") == []
        )
        assert not any(
            "delete pod -l cluster=pulsar-asp,component=broker" in call
            for call in cluster.logged("kube.log")
        )

    def test_a_red_replay_is_a_red_job(self, cluster: Cluster) -> None:
        done = cluster.run(
            "run-durability.sh",
            "eo-chaos-durability",
            "deploy/x.yaml",
            STUB_REPLAY_FAIL="1",
        )

        assert done.returncode == 1
        assert "durability-summary: produce=true replay=false" in done.stdout
        assert "chao test result : false" in (
            cluster.repo / "iterations/iter-2.log"
        ).read_text(encoding="utf-8")


class TestPlatformReady:
    """What `wait_platform_ready` waits for once the pods are Ready."""

    REPLAY = "com.ascentsream.tests.kop.ReplayConsumerMessaging"
    BY_NAME = "broker-headless"

    def test_ready_pods_are_not_enough_until_each_broker_reaches_the_others_by_name(
        self, cluster: Cluster
    ) -> None:
        # 2026-12-26, cold restart before the durability replay: 5 and 11 seconds after the
        # broker was Ready its per-pod name still did not resolve - the replay's consumer
        # joined its group half a second after its patience had run out.
        done = cluster.run(
            "run-durability.sh",
            "eo-chaos-durability",
            "deploy/x.yaml",
            STUB_NAME_UNRESOLVED_CHECKS="5",
        )

        assert done.returncode == 0, done.stderr
        assert "durability-summary: produce=true replay=true" in done.stdout
        assert "not yet reachable by name, waiting (30 tries, 2 s apart)" in done.stdout
        order = cluster.logged("order.log")
        checks = [i for i, call in enumerate(order) if self.BY_NAME in call]
        replay = next(
            i for i, call in enumerate(order) if f"launch {self.REPLAY}" in call
        )
        assert len(checks) == 8, (
            "a round passes only once every broker got through: the first five checks find "
            "the name missing, so three rounds of two fail and the fourth is clean"
        )
        assert max(checks) < replay, "nothing starts before every broker got through"
        assert (
            sum(call == "sleep 2" for call in order) == 3
        ), "a wait after each round that found a name missing"
        assert (
            done.stdout.count("not yet reachable by name") == 1
        ), "said once, not per round"

    def test_a_broker_that_stays_unreachable_by_name_is_a_cluster_that_did_not_recover(
        self, cluster: Cluster
    ) -> None:
        done = cluster.run(
            "run-durability.sh",
            "eo-chaos-durability",
            "deploy/x.yaml",
            STUB_NAME_UNRESOLVED_CHECKS="1000",
        )

        assert done.returncode == 2
        assert (
            "durability-summary: produce=true replay=not-run (cluster did not recover)"
            in (done.stdout)
        )
        assert "cannot reach every broker by its per-pod name" in done.stdout
        assert calls_of(cluster, self.REPLAY) == [], "nothing reads a cluster like that"
        checks = [call for call in cluster.logged("kube.log") if self.BY_NAME in call]
        assert len(checks) == 60, "thirty rounds of two brokers, then it gives up"

    def test_brokers_that_find_each_other_at_once_cost_no_wait(
        self, cluster: Cluster
    ) -> None:
        done = cluster.run("run-durability.sh", "eo-chaos-durability", "deploy/x.yaml")

        assert done.returncode == 0, done.stderr
        assert "not yet reachable by name" not in done.stdout
        order = cluster.logged("order.log")
        assert sum(self.BY_NAME in call for call in order) == 2, "one check per broker"

    BROKERS = "get pods -l cluster=pulsar-asp,component=broker,!job-name -o name"
    DELETE = (
        "kubectl -n pulsar-cluster delete pod -l cluster=pulsar-asp,component=broker"
    )
    READY_WAIT = (
        "kubectl -n pulsar-cluster wait pod -l cluster=pulsar-asp,!job-name "
        "--for=condition=Ready --timeout=300s"
    )

    def test_brokers_recreated_after_the_delete_are_waited_for(
        self, cluster: Cluster
    ) -> None:
        # 2026-12-28, attempt 16: the delete returned once the old pods were gone and the
        # readiness wait listed the pods before the StatefulSet had recreated the two
        # brokers. It confirmed the other seven and returned after 0.8 s; the ZooKeeper
        # probe that came next failed within 0.14 s - too fast to have run inside the
        # broker - and was reported as "cannot reach ZooKeeper". The replay never ran.
        done = cluster.run(
            "run-durability.sh",
            "eo-chaos-durability",
            "deploy/x.yaml",
            STUB_BROKERS_ABSENT_LISTINGS="2",
        )

        assert done.returncode == 0, done.stderr
        assert "durability-summary: produce=true replay=true" in done.stdout
        order = cluster.logged("order.log")
        listings = [i for i, call in enumerate(order) if self.BROKERS in call]
        assert len(listings) == 6, (
            "the brokers are counted before the delete, then until the two are back "
            "(two listings find none), then once by the ZooKeeper probe and once by the "
            "by-name check"
        )
        wait = order.index(self.READY_WAIT)
        assert (
            wait > listings[3]
        ), "the readiness wait starts only once the brokers are back"
        delete = order.index(self.DELETE)
        between = order[delete:wait]
        assert (
            sum(call == "sleep 1" for call in between) == 2
        ), "a second after each listing that found none"
        assert (
            done.stdout.count("waiting for the 2 deleted brokers to be recreated") == 1
        ), "said once, not per listing"

    def test_brokers_that_never_come_back_stop_the_job(self, cluster: Cluster) -> None:
        done = cluster.run(
            "run-durability.sh",
            "eo-chaos-durability",
            "deploy/x.yaml",
            # unreachable on purpose: the stubbed sleep does not pass time, so the loop
            # spins, and a knob it could reach would let the brokers "come back" in time
            STUB_BROKERS_ABSENT_LISTINGS="999999999",
            BROKERS_BACK_TIMEOUT="3",
        )

        assert done.returncode == 2
        assert (
            "durability-summary: produce=true replay=not-run (cluster did not recover)"
            in done.stdout
        )
        assert "ERROR: only 0 of the 2 deleted brokers are listed" in done.stdout
        assert calls_of(cluster, self.REPLAY) == [], "nothing reads a cluster like that"

    def test_no_broker_listed_before_the_restart_is_not_waited_away(
        self, cluster: Cluster
    ) -> None:
        # An empty listing is not a cluster without brokers - phase one has just produced
        # through them. Waiting for "none" would return at once and switch the wait off.
        done = cluster.run(
            "run-durability.sh",
            "eo-chaos-durability",
            "deploy/x.yaml",
            STUB_NO_BROKERS_BEFORE_DELETE="1",
        )

        assert done.returncode == 2
        assert "ERROR: no broker pod was listed before the restart" in done.stdout
        assert calls_of(cluster, self.REPLAY) == [], "nothing reads a cluster like that"

    def test_brokers_recreated_at_once_cost_no_wait(self, cluster: Cluster) -> None:
        done = cluster.run("run-durability.sh", "eo-chaos-durability", "deploy/x.yaml")

        assert done.returncode == 0, done.stderr
        order = cluster.logged("order.log")
        between = order[order.index(self.DELETE) : order.index(self.READY_WAIT)]
        assert not any(
            call.startswith("sleep") for call in between
        ), "the brokers are back by the time the delete returns: nothing to wait for"
        assert "deleted brokers to be recreated" not in done.stdout


class TestRunBaseline:
    def test_both_phases_run_against_the_one_cluster(self, cluster: Cluster) -> None:
        done = cluster.run(
            "run-baseline.sh", "baseline", "deploy/chaos-mesh/no-chaos.yaml"
        )

        assert done.returncode == 0, done.stderr
        assert "baseline-summary: eo=true alo=true" in done.stdout
        eo = calls_of(cluster, "com.ascentsream.tests.kop.ExactlyOnceMessaging")
        alo = calls_of(cluster, "com.ascentsream.tests.kop.AtLeastOnceMessaging")
        assert [c.split()[1] for c in eo] == [
            "SKIP_HELPERS=0",
            "SKIP_HELPERS=1",
            "SKIP_HELPERS=1",
        ], "the helper loops run in the first iteration of the whole job"
        assert [c.split()[1] for c in alo] == [
            "SKIP_HELPERS=1"
        ] * 3, "helpers run once per job"
        assert "GROUP_ID=group-1" in eo[0] and "GROUP_ID=group-3" in eo[2]
        assert (
            "GROUP_ID=group-4" in alo[0] and "GROUP_ID=group-6" in alo[2]
        ), "the second phase numbers its iterations from 4"
        assert all("TOPIC=at-least-once" in call for call in alo)
        assert all("TOPIC=transaction-1,transaction-2" in call for call in eo)
        # the phases' logs survive side by side, six in all
        kept = sorted(
            p.name
            for p in cluster.repo.glob("iterations-*/iter-*.log")
            if not p.name.endswith(".first-failure.log")
        )
        assert kept == [f"iter-{n}.log" for n in range(1, 7)]
        assert "iteration-summary: iter-1=true iter-2=true iter-3=true" in done.stdout
        assert "iteration-summary: iter-4=true iter-5=true iter-6=true" in done.stdout

    def test_a_red_eo_phase_skips_the_alo_phase(self, cluster: Cluster) -> None:
        done = cluster.run(
            "run-baseline.sh", "baseline", "deploy/x.yaml", STUB_FAIL_AT="2"
        )

        assert done.returncode == 1
        assert "baseline-summary: eo=false alo=not-run" in done.stdout
        assert calls_of(cluster, "com.ascentsream.tests.kop.AtLeastOnceMessaging") == []


class TestExecutableBit:
    def test_every_script_the_workflow_executes_directly_is_executable(self) -> None:
        # 2026-12-22: run-baseline.sh and run-durability.sh reached CI without the
        # executable bit and their jobs died with "Permission denied". The contract
        # tests run scripts through bash, so they cannot catch the mode.
        import re

        repo = SCRIPTS.parent
        referenced = set(
            re.findall(
                r"scripts/[a-z0-9_-]+\.sh",
                repo.joinpath(".github/workflows/pr-tests.yml").read_text(
                    encoding="utf-8"
                ),
            )
        )
        referenced |= set(
            re.findall(
                r"scripts/[a-z0-9_-]+\.sh",
                repo.joinpath(".github/actions/run-chaos-test/action.yml").read_text(
                    encoding="utf-8"
                ),
            )
        )
        assert referenced, "the workflow references shell scripts"

        missing = sorted(
            name
            for name in referenced
            if not (repo / name).exists() or not os.access(repo / name, os.X_OK)
        )
        assert missing == [], f"scripts without the executable bit: {missing}"
