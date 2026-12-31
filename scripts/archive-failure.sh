#!/usr/bin/env bash
# Archive one chao-test CI job that failed or was killed by its timeout: its log, its
# artifact bundle (harness, client and broker logs), the automatic triage and a summary
# skeleton to fill in. The archive lands in <archive-dir>/<completed at>_utc_<job>_<tag>,
# next to the other archives.
#
# usage: archive-failure.sh <archive-dir> <run-id> <job-id> ["short-cause-tag"]
#
# The sampling loop (ci-bigloop.sh) calls this for every such job of a red cycle, after it
# has already preserved the whole attempt. Needs gh (logged in), unzip and python3.
set -euo pipefail

usage='usage: archive-failure.sh <archive-dir> <run-id> <job-id> ["short-cause-tag"]'
ARCHIVE_DIR=${1:?$usage}
RUN_ID=${2:?$usage}
JOB_ID=${3:?$usage}
CAUSE_TAG=${4:-unanalyzed}

REPO=${REPO:-ascentstream/chao-test}
SCRIPTS_DIR=$(cd "$(dirname "$0")" && pwd)
[ -d "$ARCHIVE_DIR" ] || { echo "'$ARCHIVE_DIR' is not a directory" >&2; exit 2; }
TMP=$(mktemp -d "${TMPDIR:-/tmp}/chao-archive.XXXXXX")
trap 'rm -rf "$TMP"' EXIT

# --- job metadata ---
job_field() {
  gh api "repos/$REPO/actions/jobs/$JOB_ID" --jq ".$1"
}
JOB_NAME=$(job_field name | tr ' ,/' '___' | cut -c1-60)
CONCLUSION=$(job_field conclusion)
COMPLETED=$(job_field completed_at)   # e.g. 2026-12-22T14:07:04Z

# A job concludes "cancelled" when its timeout kills it: a harness that hangs is a finding
# like a failed one, and on 2026-12-23 the bundle of such a job was the only record of it.
if [ "$CONCLUSION" != "failure" ] && [ "$CONCLUSION" != "cancelled" ]; then
  echo "job $JOB_ID conclusion is '$CONCLUSION', neither failure nor cancelled - nothing to archive"
  exit 0
fi

STAMP_COMPACT=$(printf '%s\n' "$COMPLETED" | sed -E 's/[-:TZ ]//g' | cut -c1-12)
STAMP="${STAMP_COMPACT:0:8}-${STAMP_COMPACT:8:4}"   # 20261222-1407
DIR="$ARCHIVE_DIR/${STAMP}_utc_${JOB_NAME}_${CAUSE_TAG}"
mkdir -p "$DIR"

# --- job output log ---
gh api "repos/$REPO/actions/jobs/$JOB_ID/logs" > "$DIR/ci-job.log" 2>/dev/null \
  || echo "(job log unavailable)" > "$DIR/ci-job.log"

# --- artifacts (contains chao-test + pulsar logs) ---
# A job's bundle is uploaded under the name of the test it ran, which is not always the job's
# own name: the durability job is called eo-durability but ran the test eo-chaos-durability
# (so deriving the name from the job's lost its bundle). The job log names the test; a matrix
# job also carries it in its name.
TEST_NAME=$(sed -n -E 's/^ *[0-9T:.-]+Z test_name: (.+)$/\1/p' "$DIR/ci-job.log" | head -n 1 | tr -d '\r')
if [ -z "$TEST_NAME" ]; then
  TEST_NAME=$(job_field name | sed -n 's/^.*(\([^,]*\),.*$/\1/p' | tr -d ' ')
fi
ARTIFACT_NAME="artifacts-$TEST_NAME"
# A rerun wipes the previous attempt's artifacts, and gh run download always serves the newest
# attempt's. Archiving a job of an earlier attempt would thus put another attempt's bundle
# under this job's name, so the attempt is compared first and the bundle is only fetched while
# the run is still on the job's own.
RUN_ATTEMPT=$(gh run view "$RUN_ID" --repo "$REPO" --json attempt --jq '.attempt' 2>/dev/null || true)
JOB_ATTEMPT=$(job_field run_attempt 2>/dev/null || true)
if [ -n "$RUN_ATTEMPT" ] && [ -n "$JOB_ATTEMPT" ] && [ "$RUN_ATTEMPT" != "$JOB_ATTEMPT" ]; then
  echo "(bundle not fetched: the job ran in attempt $JOB_ATTEMPT, the run is on attempt $RUN_ATTEMPT - a rerun wipes the earlier attempt's artifacts)" >> "$DIR/ci-job.log"
elif gh run download "$RUN_ID" --repo "$REPO" --name "$ARTIFACT_NAME" --dir "$TMP" 2>/dev/null; then
  ZIP=$(find "$TMP" -name "*.zip" | head -n 1)
  if [ -n "$ZIP" ]; then unzip -q "$ZIP" -d "$TMP/x" && cp -R "$TMP/x/artifacts/"* "$DIR/" 2>/dev/null || true; fi
else
  echo "(artifact '$ARTIFACT_NAME' unavailable - check retention/upload)" >> "$DIR/ci-job.log"
fi

# --- what was tested, and a first assessment ---
# Both come with the bundle from CI (scripts/build-info.sh, scripts/triage.py): build-info.txt
# names the commit, the images and the SHA-256 of the KoP nar of every broker; triage.md is
# the triage. A bundle from before they existed gets its triage here, from this checkout.
if [ ! -s "$DIR/triage.md" ] && [ -f "$SCRIPTS_DIR/triage.py" ]; then
  python3 "$SCRIPTS_DIR/triage.py" "$DIR" >/dev/null 2>"$DIR/triage.error" \
    || { echo "(triage failed: $(head -c 300 "$DIR/triage.error"))" > "$DIR/triage.md"; }
  rm -f "$DIR/triage.error"
fi

# --- summary skeleton ---
# the streams harness calls its producer the processor; a harness that died resetting its
# topic says so, where any other death is logged as an unexpected error
VERDICT=$(grep -E "chao test result|sent msg : suc|Waiting for .* exceed|producer (wedge|incomplete)|processor wedge|topic reset failed" "$DIR/ci-job.log" 2>/dev/null | tail -5 || true)
BUILD_INFO=$(cat "$DIR/build-info.txt" 2>/dev/null || echo "(none: this bundle is from before the build info existed)")
TRIAGE=$(sed '1d' "$DIR/triage.md" 2>/dev/null || echo "(none)")

cat > "$DIR/summary.md" <<EOF
# ${JOB_NAME} 失败归档 — ${CAUSE_TAG}

- **时间**:$(echo "$COMPLETED" | cut -c1-16 | tr 'T' ' ') UTC
- **CI**:run https://github.com/$REPO/actions/runs/${RUN_ID} / job https://github.com/$REPO/actions/jobs/${JOB_ID}

## CI verdict 关键行

\`\`\`
${VERDICT}
\`\`\`

## 构建指纹(测的是哪个构建)

\`\`\`
${BUILD_INFO}
\`\`\`

## 自动初判(机器给出,是起点不是结论;签名与证据行见 triage.md)

${TRIAGE}

## 一句话根因

(待补)

## 关键时间线

(待补)

## 关键证据(本目录文件)

- ci-job.log — job 完整输出
- triage.md — 自动初判:识别出的签名与各自的证据行
- build-info.txt — commit、镜像、每台 broker 的 KoP nar 哈希
- metrics/ — 每轮指标(iter-N.json、iterations.tsv)
- chao-test/ — harness 日志、各轮日志(iterations/)、客户端 DEBUG 日志(data/logs/)
- chao-test/evidence/ — 测试第一次报错那一刻的客户端日志快照(只在失败的 job 里)
- pulsar/ — broker/bookie/zookeeper 日志(如已上传)

## 处置状态

(待补)
EOF

echo "archived to: $DIR"
