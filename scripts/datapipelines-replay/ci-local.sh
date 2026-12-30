#!/bin/bash
# What this repo's nightly data-pipelines replay job would do, run locally. No workflow file.
#
#  1. Fetch the private harness at one commit. CI checks out customerio/mobile-replay-harness at a
#     pinned SHA with a deploy key; here `git archive` exports --harness-ref from a local checkout,
#     so only committed files are seen.
#  2. Replay every scenario against this checkout and write the result rows; run the suite's
#     self-tests (scenario parsing, runner, hand-off log seam guards).
#  3. Run the harness gate, which grades each run's dumped stream: public.log (what a public Actions log may show), report.txt (details)
#     and slack.json (the messages the job would post) under --out.
#
# Usage: scripts/datapipelines-replay/ci-local.sh [--harness-repo <path>] [--harness-ref <ref>] [--out <dir>]
#   --harness-repo  default: the mobile-replay-harness checkout beside this repo
#   --harness-ref   default: origin/main
#   --out           default: a new directory under $TMPDIR
# Env passed to the tests: REPLAY_REPS (default 5, the nightly's), REPLAY_PROCESSES (runs at once, each
# in its own JVM; default the performance cores), REPLAY_SKIP_PIN_CHECK=1 (see run.sh).
# Exit: 1 on a setup failure (the Segment pin doesn't match the harness's included) or a failing self-test; otherwise the gate's: 0 green (warnings allowed),
# 1 unexpected results, 2 nothing ran, a scenario is missing or the run wrote no manifest.
set -u
cd "$(dirname "$0")/../.."
. scripts/datapipelines-replay/common.sh
export REPLAY_REPS="${REPLAY_REPS:-5}"

repo="../mobile-replay-harness" ref="origin/main" out=""
while [ $# -gt 0 ]; do
  case "$1" in
    --harness-repo) repo="$2"; shift 2 ;;
    --harness-ref) ref="$2"; shift 2 ;;
    --out) out="$2"; shift 2 ;;
    *) echo "unknown argument: $1" >&2; exit 64 ;;
  esac
done
[ -n "$out" ] || out=$(mktemp -d "${TMPDIR:-/tmp}/datapipelines-replay-android.XXXXXX")
mkdir -p "$out" && out=$(cd "$out" && pwd)

sha=$(git -C "$repo" rev-parse --verify --quiet "$ref^{commit}")
if [ -z "$sha" ]; then
  echo "::error::Harness setup failed: $ref is not a commit in $repo."
  exit 1
fi
harness=$(mktemp -d "${TMPDIR:-/tmp}/datapipelines-harness.XXXXXX")
# The export is a throwaway copy of the harness at $sha
trap 'rm -rf "$harness"' EXIT
git -C "$repo" archive "$sha" scenarios/datapipelines known-failures/datapipelines \
  tools/datapipelines_gate.py tools/grade_datapipelines.py tools/segment_pin_check.py guards/segment-pins.json \
  | tar -x -C "$harness"
count=$(find "$harness/scenarios/datapipelines" -maxdepth 1 -name '*.scenario.ndjson' | wc -l | tr -d ' ')
if [ "$count" -eq 0 ]; then
  echo "::error::Harness setup failed: mobile-replay-harness@$sha has no scenarios/datapipelines/*.scenario.ndjson."
  exit 1
fi
echo "Harness @ $sha: $count scenario file(s)."
check_segment_pin "$harness" || exit 1

# Rows from an earlier run would be graded again
rm -rf "$out/results"
REPLAY_RUN_HARNESS="$sha" replay_and_self_test "$harness/scenarios/datapipelines" "$out/results" "$out/gradle.log"
tests=$?
if [ "$tests" -eq 1 ]; then
  echo "::error::The scenario-tests module did not build or its tests could not run."
  exit 1
fi

python3 -I "$harness/tools/datapipelines_gate.py" --platform android --results "$out/results" \
  --scenarios "$harness/scenarios/datapipelines" --known "$harness/known-failures/datapipelines/android.json" \
  --flaky "$harness/known-failures/datapipelines/flaky-android.json" --out "$out" > /dev/null
code=$?
cat "$out/public.log"
if [ "$tests" -ne 0 ]; then
  echo "::error::A self-test failed."
  exit 1
fi
exit $code
