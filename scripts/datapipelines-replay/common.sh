#!/bin/bash
# Sourced by run.sh and ci-local.sh, from the repo root: replays the scenarios and runs the suite's
# self-tests in one Gradle invocation.

# Runs at once, each in its own JVM: one per performance core unless REPLAY_PROCESSES says otherwise.
if [ -z "${REPLAY_PROCESSES:-}" ]; then
  case "$(uname -s)" in
    Darwin) REPLAY_PROCESSES=$(sysctl -n hw.perflevel0.physicalcpu 2>/dev/null || sysctl -n hw.ncpu) ;;
    Linux) REPLAY_PROCESSES=$(nproc) ;;
  esac
fi
export REPLAY_PROCESSES

# What ran, for the manifest's `run` description (the caller sets REPLAY_RUN_HARNESS)
REPLAY_RUN_SDK_COMMIT=$(git rev-parse HEAD 2>/dev/null)
if [ -n "$(git status --porcelain 2>/dev/null)" ]; then REPLAY_RUN_SDK_DIRTY=true; else REPLAY_RUN_SDK_DIRTY=false; fi
REPLAY_RUN_GRADLE=$(sed -n 's|^distributionUrl=.*gradle-\(.*\)-[a-z]*\.zip$|\1|p' gradle/wrapper/gradle-wrapper.properties)
export REPLAY_RUN_SDK_COMMIT REPLAY_RUN_SDK_DIRTY REPLAY_RUN_GRADLE

# replay_and_self_test <scenarios dir> <results dir> <gradle log>
# Runs every :scenario-tests unit test (the replay and its self-tests) and the hand-off log's seam
# guards in :datapipelines. Gradle exits 0 on failing tests here
# (ignoreFailures), so the JUnit XML decides. A failing replay (ReplayFileTest) is left to the gate,
# which reads its rows. Returns 1 when the build or the test task failed (no rows to grade), 3 when a
# self-test failed or none ran (the rows are still there to grade).
replay_and_self_test() {
  local scenarios="$1" results="$2" log="$3"
  local xml_dirs=(scenario-tests/build/test-results/testDebugUnitTest datapipelines/build/test-results/testDebugUnitTest)
  # Last run's XML would otherwise be read as this run's
  rm -rf "${xml_dirs[@]}"
  CIO_DATAPIPELINES_SCENARIOS="$scenarios" CIO_DATAPIPELINES_RESULTS="$results" \
    ./gradlew :scenario-tests:testDebugUnitTest --rerun \
    :datapipelines:testDebugUnitTest --rerun --tests '*DataPipelinesLogTail*' --tests '*SegmentSeamLint*' > "$log" 2>&1
  if [ $? -ne 0 ]; then
    grep -E '^(FAILURE|\* What went wrong|e: |> )' "$log" | head -40
    echo "The scenario-tests module did not build or its tests could not run (log: $log)."
    return 1
  fi
  python3 -I - "${xml_dirs[@]}" <<'EOF'
import pathlib, sys, xml.etree.ElementTree as ET

REPLAY = "io.customer.scenariotests.ReplayFileTest"
failed, replay_failed, ran = [], [], {}
for directory in sys.argv[1:]:
    files = sorted(pathlib.Path(directory).glob("TEST-*.xml"))
    ran[directory] = 0
    for path in files:
        for case in ET.parse(path).getroot().iter("testcase"):
            name = "%s.%s" % (case.get("classname"), case.get("name"))
            if case.find("skipped") is None:
                ran[directory] += 1
            if case.find("failure") is not None or case.find("error") is not None:
                (replay_failed if case.get("classname") == REPLAY else failed).append(name)
problems = ["no test ran in %s" % d for d, count in ran.items() if count == 0]
for name in replay_failed:
    print("Replay harness problem (the gate sees its rows): %s" % name)
for name in failed:
    problems.append("failed: %s" % name)
total = sum(ran.values())
if problems:
    print("Self-tests: %d ran, FAILED:\n  %s" % (total, "\n  ".join(problems)))
    sys.exit(1)
print("Self-tests: %d ran, all passed." % total)
EOF
  [ $? -eq 0 ] || return 3
}

# check_segment_pin <harness dir>
# Stops before replaying when this checkout pins a Segment version other than the one the harness was
# checked against (its guards/segment-pins.json): the runner and the grader rely on how Segment behaves
# at that version, and a bump can change it without a compile error. REPLAY_SKIP_PIN_CHECK=1 replays
# anyway, for re-checking a bump before the pin is updated. Returns 1 on a mismatch or no pin found.
check_segment_pin() {
  local harness="$1"
  if [ "${REPLAY_SKIP_PIN_CHECK:-}" = 1 ]; then
    echo "Segment pin check skipped (REPLAY_SKIP_PIN_CHECK=1): results may reflect a Segment version the harness wasn't checked against."
    return 0
  fi
  if ! python3 -I "$harness/tools/segment_pin_check.py" --platform android --sdk .; then
    echo "::error::Replay stopped: re-check what guards/segment-pins.json lists in the harness, then update the pin there, or set REPLAY_SKIP_PIN_CHECK=1 to replay anyway."
    return 1
  fi
}
