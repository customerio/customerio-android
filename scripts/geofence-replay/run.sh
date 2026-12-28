#!/bin/bash
# Replays the geofence scenarios against this checkout on the shared replay runner (:scenario-tests with
# REPLAY_MODULE=geofence) and grades them with the harness gate. The geofence replay job runs this, and so
# can you: it reads the harness checkout as it is on disk, uncommitted changes included.
#
# Usage: scripts/geofence-replay/run.sh [--harness <mobile-replay-harness checkout>] [--out <dir>] [--only <names>]
#   --harness  default: the mobile-replay-harness checkout beside this repo
#   --out      default: scenario-tests/build/geofence-replay-run
#   --only     comma-separated scenario names (no .scenario.ndjson): replay and grade just these, for
#              example the concurrent-* ones at 200 reps
# Env passed to the tests: REPLAY_REPS (default 1), REPLAY_PROCESSES (runs at once, each in its own JVM;
# default half the cores).
# Gradle's output stays in <out>/gradle.log, since a test that throws while replaying can put scenario
# content into it. A build that could not run shows its tail; the gate's public.log is printed.
# Exit: 1 when the build or the test task failed; otherwise the gate's: 0 green (warnings allowed),
# 1 unexpected results, 2 nothing ran, a scenario is missing or the run wrote no manifest.
set -u
cd "$(dirname "$0")/../.."

harness="../mobile-replay-harness" out="scenario-tests/build/geofence-replay-run" only=""
while [ $# -gt 0 ]; do
  case "$1" in
    --harness) harness="$2"; shift 2 ;;
    --out) out="$2"; shift 2 ;;
    --only) only="$2"; shift 2 ;;
    *) echo "unknown argument: $1" >&2; exit 64 ;;
  esac
done
harness=$(cd "$harness" && pwd) || exit 64
scenarios="$harness/scenarios/geofence"
[ -d "$scenarios" ] || { echo "::error::Harness setup failed: $scenarios does not exist."; exit 64; }
mkdir -p "$out" && out=$(cd "$out" && pwd)

# A subset gets a scenarios directory of its own, so the gate does not read the others as missing
if [ -n "$only" ]; then
  subset="$out/scenarios"
  rm -rf "$subset" && mkdir -p "$subset"
  for name in ${only//,/ }; do
    if [ ! -f "$scenarios/$name.scenario.ndjson" ]; then
      echo "::error::No geofence scenario named $name."
      exit 64
    fi
    cp "$scenarios/$name.scenario.ndjson" "$subset/"
  done
  scenarios="$subset"
fi

REPLAY_RUN_HARNESS=$(git -C "$harness" rev-parse HEAD 2>/dev/null || echo "$harness")
[ -n "$(git -C "$harness" status --porcelain 2>/dev/null)" ] && REPLAY_RUN_HARNESS="$REPLAY_RUN_HARNESS-dirty"
REPLAY_RUN_SDK_COMMIT=$(git rev-parse HEAD 2>/dev/null)
if [ -n "$(git status --porcelain 2>/dev/null)" ]; then REPLAY_RUN_SDK_DIRTY=true; else REPLAY_RUN_SDK_DIRTY=false; fi
REPLAY_RUN_GRADLE=$(sed -n 's|^distributionUrl=.*gradle-\(.*\)-[a-z]*\.zip$|\1|p' gradle/wrapper/gradle-wrapper.properties)
export REPLAY_RUN_HARNESS REPLAY_RUN_SDK_COMMIT REPLAY_RUN_SDK_DIRTY REPLAY_RUN_GRADLE

# Rows from an earlier run would be graded again, and so would its test results
rm -rf "$out/results" scenario-tests/build/test-results/testDebugUnitTest
REPLAY_MODULE=geofence REPLAY_REPS="${REPLAY_REPS:-1}" \
  CIO_DATAPIPELINES_SCENARIOS="$scenarios" CIO_DATAPIPELINES_RESULTS="$out/results" \
  ./gradlew :scenario-tests:testDebugUnitTest --tests '*ReplayFileTest*' --rerun > "$out/gradle.log" 2>&1
if [ $? -ne 0 ]; then
  grep -E '^(FAILURE|\* What went wrong|e: |> )' "$out/gradle.log" | head -40
  echo "The scenario-tests module did not build or its tests could not run (log: $out/gradle.log)."
  exit 1
fi

# Gradle exits 0 on failing tests here (ignoreFailures), and a failing replay is the gate's to grade
python3 -I "$harness/tools/datapipelines_gate.py" --module geofence --platform android --results "$out/results" \
  --scenarios "$scenarios" --known "$harness/known-failures/geofence/android.json" \
  --flaky "$harness/known-failures/geofence/flaky-android.json" --out "$out" > "$out/gate.out" 2>&1
code=$?
[ -f "$out/public.log" ] && cat "$out/public.log"
echo "Report: $out/report.txt"
exit $code
