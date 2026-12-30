#!/bin/bash
# Replays the data-pipelines scenarios against this checkout and grades them with the harness gate.
# For development: reads the harness checkout as it is on disk, uncommitted changes included.
#
# Usage: scripts/datapipelines-replay/run.sh [--harness <mobile-replay-harness checkout>] [--out <dir>]
#                                            [--scenarios <dir>] [--known <file>]
#   --harness  default: the mobile-replay-harness checkout beside this repo
#   --scenarios  default: the harness's scenarios/datapipelines (scenarios/datapipelines-lane holds the
#                lane's new-contract versions, with known-failures/datapipelines-lane/android.json as --known)
#   --known    default: the harness's known-failures/datapipelines/android.json
#   --out      default: scenario-tests/build/datapipelines-replay-run
# Runs the suite's self-tests too (scenario parsing, runner, hand-off log seam guards).
# Env passed to the tests: REPLAY_REPS (default 1), REPLAY_SCENARIOS (comma-separated names),
# REPLAY_MUTATION (see OutputMutation), REPLAY_UPLOADS (see UploadListener), REPLAY_PROCESSES (runs at
# once, each in its own JVM; default the performance cores), REPLAY_SKIP_PIN_CHECK=1 (replay even when
# this checkout's Segment pin isn't the one the harness was checked against; see check_segment_pin).
# Exit: 1 when the Segment pin doesn't match the harness's or a self-test fails; otherwise the gate's: 0 green (warnings allowed), 1 unexpected
# results, 2 nothing ran, a scenario is missing or the run wrote no manifest.
set -u
cd "$(dirname "$0")/../.."
. scripts/datapipelines-replay/common.sh
export REPLAY_REPS="${REPLAY_REPS:-1}"

harness="../mobile-replay-harness" out="scenario-tests/build/datapipelines-replay-run" scenarios="" known=""
while [ $# -gt 0 ]; do
  case "$1" in
    --harness) harness="$2"; shift 2 ;;
    --out) out="$2"; shift 2 ;;
    --scenarios) scenarios="$2"; shift 2 ;;
    --known) known="$2"; shift 2 ;;
    *) echo "unknown argument: $1" >&2; exit 64 ;;
  esac
done
harness=$(cd "$harness" && pwd) || exit 64
scenarios=$(cd "${scenarios:-$harness/scenarios/datapipelines}" && pwd) || exit 64
known=${known:-$harness/known-failures/datapipelines/android.json}
# The working tree is what's read: its commit, `-dirty` when it has changes
REPLAY_RUN_HARNESS=$(git -C "$harness" rev-parse HEAD 2>/dev/null || echo "$harness")
[ -n "$(git -C "$harness" status --porcelain 2>/dev/null)" ] && REPLAY_RUN_HARNESS="$REPLAY_RUN_HARNESS-dirty"
export REPLAY_RUN_HARNESS
mkdir -p "$out" && out=$(cd "$out" && pwd)
check_segment_pin "$harness" || exit 1

# Rows from an earlier run would be graded again
rm -rf "$out/results"
replay_and_self_test "$scenarios" "$out/results" "$out/gradle.log"
tests=$?
[ "$tests" -eq 1 ] && exit 1

python3 -I "$harness/tools/datapipelines_gate.py" --platform android --results "$out/results" \
  --scenarios "$scenarios" --known "$known" \
  --flaky "$harness/known-failures/datapipelines/flaky-android.json" --out "$out"
code=$?
echo "Report: $out/report.txt"
if [ "$tests" -ne 0 ]; then
  echo "A self-test failed (log: $out/gradle.log)."
  exit 1
fi
exit $code
