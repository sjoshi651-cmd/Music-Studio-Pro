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
gradle -PruntimeEmulator connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.notClass=com.musicstudiopro.DrumSepRuntimeTest,com.musicstudiopro.StemSeparatorRuntimeTest,com.musicstudiopro.ModelManagerRuntimeTest,com.musicstudiopro.RoformerParityRuntimeTest,com.musicstudiopro.AdvancedPipelineRuntimeTest --stacktrace || status=1
cp -r app/build/outputs/androidTest-results runtime-diagnostics/regression-results || true
adb shell am force-stop com.musicstudiopro || true
gradle -PruntimeEmulator connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.musicstudiopro.DrumSepRuntimeTest --stacktrace || status=1
cp -r app/build/outputs/androidTest-results runtime-diagnostics/drumsep-results || true
for test in com.musicstudiopro.StemSeparatorRuntimeTest com.musicstudiopro.ModelManagerRuntimeTest; do
  adb shell am force-stop com.musicstudiopro || true
  gradle -PruntimeEmulator connectedDebugAndroidTest "-Pandroid.testInstrumentationRunnerArguments.class=$test" --stacktrace || status=1
  cp -r app/build/outputs/androidTest-results "runtime-diagnostics/$test" || true
done
if [ -s app/src/main/assets/roformer-test/input.f32 ]; then
  for test in com.musicstudiopro.RoformerParityRuntimeTest com.musicstudiopro.AdvancedPipelineRuntimeTest; do
    adb shell am force-stop com.musicstudiopro || true
    gradle -PruntimeEmulator connectedDebugAndroidTest "-Pandroid.testInstrumentationRunnerArguments.class=$test" --stacktrace || status=1
    cp -r app/build/outputs/androidTest-results "runtime-diagnostics/$test" || true
  done
else
  echo "RoFormer production tests not requested: reference run input missing"
fi
adb shell dumpsys activity exit-info com.musicstudiopro || true
adb logcat -b crash -d || true
grep -Ei 'DemucsMemory|DrumSepMemory|lmkd.*kill|lowmemorykiller|Fatal signal|OutOfMemory' runtime-diagnostics/logcat.txt | tail -100 || true
exit "$status"
