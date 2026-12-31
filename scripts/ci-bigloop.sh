#!/usr/bin/env bash
# The sampling loop: rerun the branch's chaos-test run again and again - MAX_CYCLES times or
# until the deadline, whichever comes first - and keep what is worth keeping.
#
# usage: ci-bigloop.sh <archive-dir> [deadline as ISO-UTC, default tomorrow 08:00 local] [max cycles, default 40]
#
# The loop follows the newest sampling run (push or pull_request) of the branch: a new push
# switches it to the new run. A run accepts at most 50 attempts, so when the rerun no longer
# takes the loop stops loudly instead of re-analysing the same finished attempt forever - a
# fresh push is needed then. A rerun request that is accepted but never answered is given
# up after RERUN_POST_TIMEOUT seconds; whether it took is read from the attempt number.
#
# The goal is runner utilisation, so between cycles nothing is kept that nobody reads: a green
# cycle preserves nothing at all and reruns at once; any other cycle preserves everything
# (evidence) with DOWNLOAD_JOBS-wide downloads - serial downloads once spent 44% of the loop's
# wall clock - and every job that failed or was killed by its timeout is archived by
# archive-failure.sh, which sits next to this script. Downloads must finish before the rerun
# either way: a rerun wipes the previous attempt's artifacts on GitHub's side.
#
# Where things go, under <archive-dir>: ci-bigloop.log (the loop's own log),
# loop-metrics/run-<run>/cycle-<n>-attempt-<m>/ (the metrics of every red cycle) and
# loop-last-cycle/ (the bundles of the latest red cycle, overwritten by the next red one).
#
# Environment: BRANCH (default: the branch of the checkout this script lives in), REPO
# (default ascentstream/chao-test), WORKFLOW (default pr-tests.yml), LOG (default
# <archive-dir>/ci-bigloop.log) and the knobs listed below. Needs gh, logged in, and perl
# to bound a rerun request (without it the request is waited for as long as it takes).
set -u

usage='usage: ci-bigloop.sh <archive-dir> [deadline as ISO-UTC] [max cycles]'
ARCHIVE_DIR=${1:?$usage}
DEADLINE_ISO=${2:-}
MAX_CYCLES=${3:-40}

[ -d "$ARCHIVE_DIR" ] || { echo "'$ARCHIVE_DIR' is not a directory" >&2; exit 2; }
REPO=${REPO:-ascentstream/chao-test}
WORKFLOW=${WORKFLOW:-pr-tests.yml}
LOG=${LOG:-$ARCHIVE_DIR/ci-bigloop.log}
DOWNLOAD_JOBS=${DOWNLOAD_JOBS:-4}
# unattended safeguards: full forensic bundles are 100-800MB each, and a failure
# that wide says more about the harness than about the product
MAX_ARCHIVES_PER_CYCLE=3
MASS_FAILURE_JOBS=8
POLL=${POLL:-30}
RERUN_SETTLE_SECONDS=${RERUN_SETTLE_SECONDS:-15}
RERUN_RETRY_SLEEP=${RERUN_RETRY_SLEEP:-30}
# A cycle that fails this fast did not fail in a test: the build job, the checkout or the
# network did. Rerunning burns the run's attempts (50 at most) without producing a sample.
FAST_FAILURE_SECONDS=${FAST_FAILURE_SECONDS:-300}
# A rerun request can be accepted and never answer: on 2026-12-30 each one held the loop
# for over an hour while its attempt ran unseen. It is given up after this many seconds;
# whether it took is read from the attempt number.
RERUN_POST_TIMEOUT=${RERUN_POST_TIMEOUT:-90}
# Right after a rerun the status can still answer the attempt before, so a "completed"
# counts as the new attempt's result only once the run has been seen running, or has said
# so for this long.
RERUN_VISIBLE_SECONDS=${RERUN_VISIBLE_SECONDS:-120}

say() { echo "$*" >> "$LOG"; }
touch "$LOG"

# The branch is the one this checkout is on, so that a loop started from a feature branch
# samples that branch; outside a checkout it has to be named.
SCRIPTS_DIR=$(cd "$(dirname "$0")" && pwd)
BRANCH=${BRANCH:-$(git -C "$SCRIPTS_DIR" rev-parse --abbrev-ref HEAD 2>/dev/null || true)}
if [ -z "$BRANCH" ]; then
  say "FATAL: no branch to sample: start the loop from a checkout of the repository, or set BRANCH"
  exit 2
fi
ARCHIVER="$SCRIPTS_DIR/archive-failure.sh"
if [ ! -x "$ARCHIVER" ]; then
  say "FATAL: $ARCHIVER is missing or not executable - it archives the failed jobs of a red cycle"
  exit 2
fi

DEADLINE=
if [ -n "$DEADLINE_ISO" ]; then
  DEADLINE=$(date -u -j -f "%Y-%m-%dT%H:%M:%SZ" "$DEADLINE_ISO" +%s 2>/dev/null || date -u -d "$DEADLINE_ISO" +%s 2>/dev/null)
else
  DEADLINE=$(date -j -f "%Y-%m-%d %H:%M:%S" "$(date -v+1d +%Y-%m-%d) 08:00:00" +%s 2>/dev/null \
    || date -d "tomorrow 08:00" +%s 2>/dev/null)
fi
if [ -z "$DEADLINE" ] || [ "$DEADLINE" -le "$(date +%s)" ]; then
  say "FATAL: deadline '$DEADLINE_ISO' is missing, not ISO-UTC, or already passed ($(date -u '+%Y-%m-%dT%H:%M:%SZ'))"
  exit 1
fi
deadline_as_iso() {
  date -u -d "@$DEADLINE" '+%Y-%m-%dT%H:%M:%SZ' 2>/dev/null || date -u -r "$DEADLINE" '+%Y-%m-%dT%H:%M:%SZ'
}

# The newest sampling run of the branch. workflow_dispatch runs of the same
# branch are left out on purpose: they only run the on-demand lanes.
latest_run() {
  gh run list --repo "$REPO" --workflow "$WORKFLOW" --branch "$BRANCH" --limit 5 \
    --json databaseId,event --jq '[.[] | select(.event=="pull_request" or .event=="push")][0].databaseId' 2>/dev/null
}
# A status query that answers nothing is a network hiccup until it keeps
# happening: on 2026-12-23 one empty answer stopped an unattended loop for good.
# Each query is retried STATUS_RETRIES times, STATUS_RETRY_SLEEP apart, and gh's
# own error text goes to the log instead of /dev/null.
STATUS_RETRIES=${STATUS_RETRIES:-10}
STATUS_RETRY_SLEEP=${STATUS_RETRY_SLEEP:-60}
run_status() {
  local try out
  for try in $(seq 1 "$STATUS_RETRIES"); do
    out=$(gh run view "$RUN" --repo "$REPO" --json status,conclusion --jq '.status+"/"+(.conclusion//"-")' 2>>"$LOG")
    if [ -n "$out" ]; then
      [ "$try" -gt 1 ] && say "status query succeeded on try $try"
      printf '%s\n' "$out"
      return 0
    fi
    say "status query answered nothing (try $try of $STATUS_RETRIES)"
    sleep "$STATUS_RETRY_SLEEP"
  done
  return 1
}
run_attempt() {
  gh run view "$RUN" --repo "$REPO" --json attempt --jq '.attempt' 2>/dev/null
}

# How long an attempt ran by GitHub's clock, in seconds; empty when GitHub does not say.
attempt_seconds() {
  [ -n "${1:-}" ] || return 0
  gh api "repos/$REPO/actions/runs/$RUN/attempts/$1" \
      --jq '(.updated_at|fromdateiso8601) - (.run_started_at|fromdateiso8601)' 2>/dev/null
}

# Asks for a rerun and comes back within RERUN_POST_TIMEOUT come what may: gh waits for the
# answer as long as it takes, and an answer that never comes must not hold the loop. A
# request killed on the way out may still have been accepted; that is for the caller to read.
request_rerun() {
  local status=0
  if command -v perl >/dev/null 2>&1; then
    perl -e 'alarm shift; exec @ARGV' "$RERUN_POST_TIMEOUT" gh run rerun "$RUN" --repo "$REPO" >> "$LOG" 2>&1 || status=$?
  else
    gh run rerun "$RUN" --repo "$REPO" >> "$LOG" 2>&1 || true
  fi
  # 142 is gh killed by the alarm (128 + SIGALRM)
  [ "$status" -ne 142 ] || say "rerun request gave no answer within ${RERUN_POST_TIMEOUT}s"
}

# Returns 1 only when the run is still finished after three tries: the rerun
# did not take (the 50-attempt cap of a run, most likely).
trigger_rerun() {
  local before after try st
  case "$(run_status)" in
    "") say "status query empty, aborting loop"; return 1;;
    completed*) ;;
    *) return 0;;   # already running
  esac
  before=$(run_attempt)
  for TRY in 1 2 3; do
    request_rerun
    sleep $RERUN_SETTLE_SECONDS
    after=$(run_attempt)
    st=$(run_status)
    if { [ -n "$after" ] && [ "$after" != "$before" ]; } || [ "${st%%/*}" != "completed" ]; then
      say "rerun took: attempt ${before:-?} -> ${after:-?} $(date -u '+%H:%M:%SZ')"
      return 0
    fi
    say "rerun try $TRY did not take (attempt=$before status=$st), retrying"
    sleep $RERUN_RETRY_SLEEP
  done
  return 1
}

# One artifact download. It runs in a child shell (see download_all_artifacts), so it and
# what it uses are exported; the outcome goes to STATUS_FILE for the retry pass.
STATUS_FILE=${STATUS_FILE:-$ARCHIVE_DIR/.ci-bigloop-download-status}
download_artifact() {
  if gh run download "$RUN" --repo "$REPO" --name "$1" --dir "$2" >> "$LOG" 2>&1; then
    echo "$1 ok" >> "$STATUS_FILE"
  else
    echo "$1 failed" >> "$STATUS_FILE"
    say "  (artifact $1 download failed)"
  fi
}
export -f download_artifact say
export REPO LOG STATUS_FILE

# Download every artifact except the rebuildable image, DOWNLOAD_JOBS at a time,
# then retry whatever failed once (an overnight run had one timeout per cycle).
download_all_artifacts() {
  local dir="$1"
  rm -f "$STATUS_FILE"
  local names
  names=$(gh api "repos/$REPO/actions/runs/$RUN/artifacts" --paginate --jq '.artifacts[].name' 2>/dev/null)
  printf '%s\n' $names | grep -v '^chao-test-image$' | xargs -P "$DOWNLOAD_JOBS" -I{} bash -c 'download_artifact "$@"' _ {} "$dir"
  local failed
  failed=$(awk '$2 == "failed" {print $1}' "$STATUS_FILE" 2>/dev/null)
  if [ -n "$failed" ]; then
    printf '%s\n' $failed | xargs -P "$DOWNLOAD_JOBS" -I{} bash -c 'download_artifact "$@"' _ {} "$dir"
  fi
}

RUN=$(latest_run)
if [ -z "$RUN" ]; then say "FATAL: no run of $WORKFLOW found on $BRANCH"; exit 1; fi
export RUN
say "=== bigloop start $(date -u '+%Y-%m-%dT%H:%M:%SZ') run=$RUN attempt=$(run_attempt) cycles=$MAX_CYCLES deadline=$(deadline_as_iso) ==="

# Do not spend cycle 1 re-analysing the attempt that is already finished.
case "$(run_status)" in
  completed*)
    trigger_rerun || { say "ABORT: run $RUN cannot be rerun (attempt $(run_attempt)); a fresh push is needed to start a new run. Loop stopped."; exit 1; };;
esac

for CYCLE in $(seq 1 "$MAX_CYCLES"); do
  [ "$(date +%s)" -ge "$DEADLINE" ] && { say "=== bigloop DONE deadline reached at cycle $CYCLE ==="; exit 0; }
  ATTEMPT=$(run_attempt)
  say "=== cycle $CYCLE START $(date -u '+%H:%M:%SZ') run=$RUN attempt=$ATTEMPT ==="
  CYCLE_STARTED_AT=$(date +%s)
  # A "completed" read right after a rerun can be the attempt before (2026-12-30: four
  # cycles were "completed" 4 seconds after their rerun): it ends the cycle only once the
  # run has been seen running, or has said so for RERUN_VISIBLE_SECONDS.
  SEEN_RUNNING=no
  while true; do
    ST=$(run_status)
    if [ -z "$ST" ]; then say "cycle $CYCLE: status query empty, aborting loop"; exit 1; fi
    case "$ST" in completed*) ;; *) SEEN_RUNNING=yes; break;; esac
    [ $(( $(date +%s) - CYCLE_STARTED_AT )) -lt "$RERUN_VISIBLE_SECONDS" ] || break
    sleep $POLL
  done
  while [ "$SEEN_RUNNING" = yes ]; do
    ST=$(run_status)
    if [ -z "$ST" ]; then say "cycle $CYCLE: status query empty, aborting loop"; exit 1; fi
    case "$ST" in completed*) break;; esac
    sleep $POLL
  done
  CONC=$(gh run view "$RUN" --repo "$REPO" --json conclusion --jq '.conclusion' 2>/dev/null)
  say "cycle $CYCLE COMPLETED: $CONC $(date -u '+%H:%M:%SZ')"
  if [ "$CONC" != "success" ] && [ $(( $(date +%s) - CYCLE_STARTED_AT )) -lt "$FAST_FAILURE_SECONDS" ]; then
    # The loop's clock starts when it looks, not when the attempt does: one that ran in
    # full while a rerun request held the loop is judged by how long GitHub saw it run.
    RAN=$(attempt_seconds "$ATTEMPT")
    if [ -n "$RAN" ] && [ "$RAN" -ge "$FAST_FAILURE_SECONDS" ]; then
      say "cycle $CYCLE: the attempt ran $RAN s on its own"
    else
      say "ABORT: cycle $CYCLE failed in $(( $(date +%s) - CYCLE_STARTED_AT )) s - too fast for a test failure (build job, checkout or network). Loop stopped; nothing else runs unattended."
      exit 1
    fi
  fi
  if [ "$CONC" = "success" ]; then
    say "cycle $CYCLE: green - nothing preserved, straight to the next run"
  else
    # a run concludes "cancelled" when the timeout of a job kills it: a harness that hangs
    # for an hour is a finding like a failure, and the rerun wipes its evidence just the same
    ART="$ARCHIVE_DIR/loop-last-cycle"
    rm -rf "$ART"; mkdir -p "$ART"
    download_all_artifacts "$ART"
    # a name is only failed if its LAST attempt failed (the retry pass appends)
    ok=yes
    if [ -n "$(awk '{ seen[$1] = $2 } END { for (n in seen) if (seen[n] == "failed") print n }' "$STATUS_FILE" 2>/dev/null)" ]; then
      ok=no
    fi
    say "cycle $CYCLE: red - artifacts preserved to loop-last-cycle ($(du -sh "$ART" | cut -f1), complete=$ok)"
    # the metrics zips travel on into their own per-run directory: the trend
    # over cycles is the point of them (scripts/metrics_table.py reads it),
    # loop-last-cycle only ever holds the latest cycle's bundles
    METRICS="$ARCHIVE_DIR/loop-metrics/run-$RUN/cycle-$CYCLE-attempt-${ATTEMPT:-unknown}"
    rm -rf "$METRICS"; mkdir -p "$METRICS"
    kept=0
    for Z in "$ART"/metrics-*.zip; do
      [ -e "$Z" ] || continue
      mv "$Z" "$METRICS/" && kept=$((kept + 1))
    done
    say "cycle $CYCLE: metrics kept ($kept archives) in ${METRICS#$ARCHIVE_DIR/}"
  fi
  if [ "$CONC" != "success" ]; then
    FAILED=$(gh run view "$RUN" --repo "$REPO" --json jobs --jq '[.jobs[] | select(.conclusion=="failure" or .conclusion=="cancelled") | .databaseId] | join(",")' 2>/dev/null)
    NFAIL=0
    for J in ${FAILED//,/ }; do NFAIL=$((NFAIL + 1)); done
    say "cycle $CYCLE: $NFAIL failed or cancelled job(s)"
    ARCHIVED=0
    for J in ${FAILED//,/ }; do
      ARCHIVED=$((ARCHIVED + 1))
      if [ "$ARCHIVED" -gt "$MAX_ARCHIVES_PER_CYCLE" ]; then
        say "cycle $CYCLE: job $J NOT archived (cap of $MAX_ARCHIVES_PER_CYCLE full bundles per cycle); rerun the job later to analyse it"
        continue
      fi
      say "cycle $CYCLE: archiving failed job $J"
      bash "$ARCHIVER" "$ARCHIVE_DIR" "$RUN" "$J" "bigloop-c${CYCLE}" >> "$LOG" 2>&1
    done
    if [ "$NFAIL" -ge "$MASS_FAILURE_JOBS" ]; then
      say "ABORT: $NFAIL of the matrix jobs failed in cycle $CYCLE (threshold $MASS_FAILURE_JOBS) - a failure that wide is a harness or infrastructure problem, not a sample. Loop stopped; nothing else runs unattended."
      exit 1
    fi
  fi
  [ "$CYCLE" = "$MAX_CYCLES" ] && { say "=== bigloop DONE cycles=$MAX_CYCLES $(date -u '+%H:%M:%SZ') ==="; exit 0; }
  # never start a fresh attempt the deadline cannot pay for
  if [ "$(date +%s)" -ge "$DEADLINE" ]; then
    say "=== bigloop DONE deadline reached after cycle $CYCLE ==="
    exit 0
  fi

  # Follow the branch: a push made while the loop runs starts a new run.
  NEW=$(latest_run)
  if [ -n "$NEW" ] && [ "$NEW" != "$RUN" ]; then
    say "newer run on $BRANCH: switching from $RUN to $NEW - the cycles from here on sample the new commit"
    RUN=$NEW
  fi
  trigger_rerun || { say "ABORT: run $RUN cannot be rerun (attempt $(run_attempt)); a fresh push is needed to start a new run. Loop stopped."; exit 1; }
done
