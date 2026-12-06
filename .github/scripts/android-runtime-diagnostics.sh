#!/usr/bin/env bash
set -uo pipefail
mkdir -p runtime-diagnostics
adb logcat -c
adb logcat -b all -v threadtime > runtime-diagnostics/logcat.txt 2>&1 &
logger=$!
(
  while true; do
    date -u
    adb shell cat /proc/meminfo
    adb shell dumpsys meminfo com.musicstudiopro
    free -m
    sleep 5
  done
) > runtime-diagnostics/memory.txt 2>&1 &
sampler=$!
cleanup() {
  adb logcat -b crash -d > runtime-diagnostics/crash.txt 2>&1 || true
  adb shell dumpsys activity exit-info com.musicstudiopro > runtime-diagnostics/exit-info.txt 2>&1 || true
  kill "$logger" "$sampler" 2>/dev/null || true
}
trap cleanup EXIT
status=0
summary=runtime-diagnostics/test-groups.tsv
printf 'group\tgradle_status\tresult_status\n' > "$summary"
run_group() {
  local group="$1" expected="$2"
  shift 2
  local rc=0 result=0
  adb shell am force-stop com.musicstudiopro || true
  # Do not let an earlier successful XML file masquerade as evidence of a later run.
  rm -rf app/build/outputs/androidTest-results
  gradle -PruntimeEmulator connectedDebugAndroidTest "$@" --stacktrace || rc=$?
  local out="runtime-diagnostics/$group"
  mkdir -p "$out"
  if [ -d app/build/outputs/androidTest-results ]; then
    cp -a app/build/outputs/androidTest-results/. "$out/" || result=1
  fi
  python - "$out" "$expected" <<'PY' || result=1
import pathlib, sys, xml.etree.ElementTree as ET
root, expected = pathlib.Path(sys.argv[1]), sys.argv[2]
cases = []
for path in root.rglob("*.xml"):
    tree = ET.parse(path)
    cases.extend(tree.iter("testcase"))
executed = [c for c in cases if c.find("skipped") is None]
assert executed, "No fresh executed instrumentation tests"
if expected:
    assert any(c.get("classname") == expected for c in executed), "Requested test class did not run"
assert not any(c.find("failure") is not None or c.find("error") is not None for c in executed), "Instrumentation failures"
print("Fresh XML evidence:", len(executed), "executed test cases")
PY
  printf '%s\t%s\t%s\n' "$group" "$rc" "$result" >> "$summary"
  if [ "$rc" -ne 0 ] || [ "$result" -ne 0 ]; then status=1; fi
}
run_group regression-results "" -Pandroid.testInstrumentationRunnerArguments.notClass=com.musicstudiopro.DrumSepRuntimeTest,com.musicstudiopro.StemSeparatorRuntimeTest,com.musicstudiopro.ModelManagerRuntimeTest,com.musicstudiopro.RoformerParityRuntimeTest,com.musicstudiopro.AdvancedPipelineRuntimeTest
for test in com.musicstudiopro.DrumSepRuntimeTest com.musicstudiopro.StemSeparatorRuntimeTest com.musicstudiopro.ModelManagerRuntimeTest; do
  run_group "$test" "$test" "-Pandroid.testInstrumentationRunnerArguments.class=$test"
done
if [ -s app/src/main/assets/roformer-test/input.f32 ]; then
  for test in com.musicstudiopro.RoformerParityRuntimeTest com.musicstudiopro.AdvancedPipelineRuntimeTest; do
    run_group "$test" "$test" "-Pandroid.testInstrumentationRunnerArguments.class=$test"
  done
else
  printf 'RoFormer reference tests\tSKIPPED\tmissing fixtures\n' >> "$summary"
  echo "RoFormer production tests not requested: reference run input missing. Full parity gate remains open."
fi
cat "$summary"
adb shell dumpsys activity exit-info com.musicstudiopro || true
adb logcat -b crash -d || true
grep -Ei 'DemucsMemory|DrumSepMemory|lmkd.*kill|lowmemorykiller|Fatal signal|OutOfMemory' runtime-diagnostics/logcat.txt | tail -100 || true
exit "$status"
