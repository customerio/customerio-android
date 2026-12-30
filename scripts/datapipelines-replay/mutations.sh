#!/bin/bash
# Shows the suite catches a broken output: for each kind, one output in the captured stream of every
# run is broken on purpose (REPLAY_MUTATION, see OutputMutation) and graded by the harness's grader. An unmutated baseline
# runs first; for each kind this lists the scenarios whose grade (each rep's violations, pinning and
# duplicates) differs from the baseline's. A scenario with nothing for the kind to break stays as it was.
#
# Usage: scripts/datapipelines-replay/mutations.sh [--harness <mobile-replay-harness checkout>] [--out <dir>]
#   --harness  default: the mobile-replay-harness checkout beside this repo
#   --out      default: scenario-tests/build/datapipelines-replay-mutations
# Env: REPLAY_REPS (default 1), REPLAY_PROCESSES, REPLAY_SKIP_PIN_CHECK (see run.sh).
# Exit: 0 when every kind changed at least one scenario's grade, 1 when a kind changed none, 2 when a
# run wasn't graded (the Segment pin doesn't match the harness's, its build failed, it has no manifest, rows are missing, the gate can't grade
# them, or a rep has a dump on one side only). A run that wasn't graded never counts as caught, and
# the next kind still runs.
set -u
cd "$(dirname "$0")/../.."

harness="../mobile-replay-harness" out="scenario-tests/build/datapipelines-replay-mutations"
while [ $# -gt 0 ]; do
  case "$1" in
    --harness) harness="$2"; shift 2 ;;
    --out) out="$2"; shift 2 ;;
    *) echo "unknown argument: $1" >&2; exit 64 ;;
  esac
done
harness=$(cd "$harness" && pwd) || exit 64
export REPLAY_REPS="${REPLAY_REPS:-1}"
. scripts/datapipelines-replay/common.sh
# Every run below would stop on it, and read as a failed build
check_segment_pin "$harness" || exit 2

# A run whose build failed may have written only some rows: compared, it would pass for a grade change
built() {
  grep -q '^BUILD SUCCESSFUL' "$1/gradle.log" 2>/dev/null && return 0
  echo "$2: the run's build failed (log: $1/gradle.log)"
  return 1
}

REPLAY_MUTATION="" scripts/datapipelines-replay/run.sh --harness "$harness" --out "$out/baseline" > /dev/null
built "$out/baseline" baseline || exit 2

missed=0 ungraded=0
for kind in drop duplicate wrong_user swap missing_field wrong_delivery; do
  REPLAY_MUTATION="$kind" scripts/datapipelines-replay/run.sh --harness "$harness" --out "$out/$kind" > /dev/null
  if ! built "$out/$kind" "$kind"; then
    ungraded=1
    continue
  fi
  # Prints the kind's line; exits 1 when its grade changed nowhere, 2 when a run wasn't graded
  python3 -I - "$kind" "$out/baseline/results" "$out/$kind/results" "$harness" <<'PY'
import json, pathlib, sys

kind, baseline_dir, mutated_dir, harness = sys.argv[1], pathlib.Path(sys.argv[2]), pathlib.Path(sys.argv[3]), pathlib.Path(sys.argv[4])
sys.path.insert(0, str(harness / "tools"))
import datapipelines_gate as gate

def grades(directory):
    """Each scenario's grade: per rep, its violations, pinning and duplicates, graded from the dumps
    as the gate grades them. None without a manifest."""
    if not (directory / "manifest.json").is_file():
        return None
    rows = []
    for path in sorted(directory.glob("results-*.ndjson")):
        rows += [dict(json.loads(line), _dir=str(path.parent)) for line in path.read_text().splitlines() if line.strip()]
    ungraded = gate.grade_runs(rows, "android", harness / "scenarios/datapipelines")
    if ungraded:
        print("%s: %d run(s) can't be graded, not graded: e.g. %s" % (kind, len(ungraded), ungraded[0]))
        sys.exit(2)
    by_scenario = {}
    for row in rows:
        # A run that timed out or threw has a row and no dump, which grades as no violations
        dumped = (pathlib.Path(row["_dir"]) / "dump" / ("%s-%s.txt" % (row["scenario"], row["rep"]))).is_file()
        grade = (dumped, sorted((v["invariant"], v["detail"]) for v in row["violations"]), sorted(row["pinning"]), sorted(row["duplicates"]))
        by_scenario.setdefault(row["scenario"], []).append((row["rep"], grade))
    return {name: sorted(reps) for name, reps in by_scenario.items()}

baseline, mutated = grades(baseline_dir), grades(mutated_dir)
if baseline is None or mutated is None:
    print("%s: no rows to compare, not graded (%s has no manifest)" % (kind, baseline_dir if baseline is None else mutated_dir))
    sys.exit(2)
# A scenario or rep with no rows wasn't graded: compared, it would pass for a grade change
unrun = sorted(name for name in baseline if [rep for rep, _ in baseline[name]] != [rep for rep, _ in mutated.get(name, [])])
if unrun:
    print("%s: %d scenario(s) missing rows, not graded: %s" % (kind, len(unrun), " ".join(unrun)))
    sys.exit(2)
# A rep with a dump on one side only ended early there: its grade differs without the mutation being caught
one_sided = sorted(name for name in baseline if [grade[0] for _, grade in baseline[name]] != [grade[0] for _, grade in mutated[name]])
changed = sorted(name for name in set(baseline) | set(mutated) if name not in one_sided and baseline.get(name) != mutated.get(name))
print("%s: grade changed in %d of %d scenarios: %s" % (kind, len(changed), len(baseline), " ".join(changed) or "none"))
if one_sided:
    print("%s: %d scenario(s) dumped a rep on one side only (a run that timed out or threw), not graded: %s" % (kind, len(one_sided), " ".join(one_sided)))
    sys.exit(2)
sys.exit(0 if changed else 1)
PY
  case $? in
    0) ;;
    1) missed=1 ;;
    *) ungraded=1 ;;
  esac
done
[ "$ungraded" -ne 0 ] && exit 2
exit $missed
