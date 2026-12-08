#!/usr/bin/env bash
set -euo pipefail
mkdir -p runtime-diagnostics/sw-benchmark
root=runtime-diagnostics/sw-benchmark
test "$(adb shell getconf _NPROCESSORS_ONLN | tr -d '\r')" -ge 4
test "$(adb shell cat /proc/meminfo | awk '/^MemTotal:/ {print $2}' | tr -d '\r')" -ge 5500000
for profile in OPTIMIZED ADVANCED; do
  echo "Benchmark profile: $profile"
  adb shell am force-stop com.musicstudiopro || true
  adb logcat -c
  rm -rf app/build/outputs/androidTest-results
  (
    while true; do
      date -u
      adb shell dumpsys meminfo com.musicstudiopro
      sleep 3
    done
  ) > "$root/$profile-memory.txt" 2>&1 &
  sampler=$!
  rc=0
  gradle -PruntimeEmulator connectedDebugAndroidTest --stacktrace \
    '-Pandroid.testInstrumentationRunnerArguments.class=com.musicstudiopro.SwParityRuntimeTest#sixOutputParity' \
    "-Pandroid.testInstrumentationRunnerArguments.swProfile=$profile" \
    '-Pandroid.testInstrumentationRunnerArguments.swBenchmark=true' || rc=$?
  kill "$sampler" 2>/dev/null || true
  wait "$sampler" 2>/dev/null || true
  adb logcat -d -s SWBenchmark:I SwParity:I SWMemory:I SWSession:I SWProvider:I > "$root/$profile-log.txt"
  adb logcat -b crash -d > "$root/$profile-crash.txt" || true
  mkdir -p "$root/$profile-xml"
  if [ -d app/build/outputs/androidTest-results ]; then
    cp -a app/build/outputs/androidTest-results/. "$root/$profile-xml/"
  fi
  python .github/scripts/regression-evidence.py 'com.musicstudiopro.SwParityRuntimeTest#sixOutputParity' "$root/$profile-xml"
  test "$rc" -eq 0
  cat "$root/$profile-log.txt"
done
python - <<'PY'
import pathlib,re,json,statistics,os
root=pathlib.Path("runtime-diagnostics/sw-benchmark")
profiles={}
for name,threads in [("OPTIMIZED",4),("ADVANCED",4)]:
    log=(root/(name+"-log.txt")).read_text(errors="replace")
    if name=="ADVANCED":
        assert "SESSION_REUSE PASS" in log and "native=true" in log, "Native DSP or session reuse missing"
    matches=re.findall(r"profile=(\w+) threads=(\d+) trial=(\d+) elapsed_ms=(\d+) audio_ms=5000",log)
    assert len(matches)==2 and all(p==name and int(t)==threads and int(ms)>0 for p,t,_,ms in matches),matches
    assert sorted(int(i) for _,_,i,_ in matches)==[1,2]
    timings=[int(m[3]) for m in matches]
    parity=re.findall(r"SwParity\s*: .*relative L2=([0-9.eE+-]+)",log)
    assert len(parity)==13 and all(0<=float(p)<=.001 for p in parity),parity
    pss=[int(x) for x in re.findall(r"TOTAL PSS:\s+(\d+)",(root/(name+"-memory.txt")).read_text(errors="replace"))]
    profiles[name]={"threads":threads,"trials_ms":timings,"median_ms":statistics.median(timings),"peak_sampled_app_pss_kib":max(pss) if pss else None,"reference_parity_max_relative_l2":max(map(float,parity))}
speedup=profiles["OPTIMIZED"]["median_ms"]/profiles["ADVANCED"]["median_ms"]
report={"ram_mib":6144,"cpu_cores":4,"audio_seconds":5,"profiles":profiles,"optimized_speedup":speedup,"note":"Two synthetic 5-second trials, x86_64 Android emulator, session creation and six-stem separation included; sampled PSS is not exact peak; not physical ARM64 tablet speed."}
(root/"comparison.json").write_text(json.dumps(report,indent=2))
print(json.dumps(report,indent=2))
with open(os.environ["GITHUB_STEP_SUMMARY"],"a") as f: f.write("## SW v1.1.6 versus native acceleration speed benchmark\n\n```json\n"+json.dumps(report,indent=2)+"\n```\n")
assert speedup>1, "Native acceleration candidate did not improve median runtime versus v1.1.6; do not sign it."
PY
