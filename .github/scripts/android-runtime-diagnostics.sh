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
  python .github/scripts/regression-evidence.py "$expected" "$out" || result=1
  printf '%s\t%s\t%s\n' "$group" "$rc" "$result" >> "$summary"
  if [ "$rc" -ne 0 ] || [ "$result" -ne 0 ]; then status=1; fi
}
python .github/scripts/regression-evidence.py > runtime-diagnostics/test-inventory.json || exit 1
run_group regression-results regression-results '-Pandroid.testInstrumentationRunnerArguments.notClass=com.musicstudiopro.DrumSepRuntimeTest,com.musicstudiopro.ModelManagerRuntimeTest,com.musicstudiopro.Mdx23cCandidateRuntimeTest,com.musicstudiopro.RoformerParityRuntimeTest#productionParity,com.musicstudiopro.AdvancedPipelineRuntimeTest#combinedInference,com.musicstudiopro.SwParityRuntimeTest#sixOutputParity'
for test in com.musicstudiopro.DrumSepRuntimeTest com.musicstudiopro.ModelManagerRuntimeTest com.musicstudiopro.Mdx23cCandidateRuntimeTest; do
  run_group "$test" "$test" "-Pandroid.testInstrumentationRunnerArguments.class=$test"
done
fixtures=1
for file in wind-production.onnx model-manifest.json input.f32 spectral.f32 mask.f32 waveform.f32; do
  if [ ! -s "app/src/main/assets/roformer-test/$file" ]; then fixtures=0; fi
done
if [ "$fixtures" -eq 1 ]; then
  for test in 'com.musicstudiopro.SwParityRuntimeTest#sixOutputParity' 'com.musicstudiopro.RoformerParityRuntimeTest#productionParity' 'com.musicstudiopro.AdvancedPipelineRuntimeTest#combinedInference'; do
    run_group "${test%%#*}" "$test" "-Pandroid.testInstrumentationRunnerArguments.class=$test"
  done
else
  printf 'RoFormer reference tests\tSKIPPED\tmissing fixtures\n' >> "$summary"
  echo "RoFormer production tests not executed: reference fixtures missing. Full regression gate remains open."
  status=1
fi
cat "$summary"
adb shell dumpsys activity exit-info com.musicstudiopro || true
adb logcat -b crash -d || true
grep -Ei 'DrumSepMemory|lmkd.*kill|lowmemorykiller|Fatal signal|OutOfMemory' runtime-diagnostics/logcat.txt | tail -100 || true
exit "$status"
