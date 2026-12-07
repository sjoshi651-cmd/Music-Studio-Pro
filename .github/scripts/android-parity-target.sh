#!/usr/bin/env bash
set -euo pipefail
target="${1:?target required}"
rm -rf app/build/outputs/androidTest-results
rm -f parity-errors.txt parity-metrics.json
adb logcat -c
gradle -PruntimeEmulator connectedDebugAndroidTest '-Pandroid.testInstrumentationRunnerArguments.class=com.musicstudiopro.RoformerParityRuntimeTest#productionParity' "-Pandroid.testInstrumentationRunnerArguments.roformerTarget=$target" --stacktrace
python .github/scripts/regression-evidence.py 'com.musicstudiopro.RoformerParityRuntimeTest#productionParity' app/build/outputs/androidTest-results
adb logcat -d -s RoformerParity:I '*:S' > parity-errors.txt
cat parity-errors.txt
python .github/scripts/verify-parity-metrics.py "$target" parity-errors.txt > parity-metrics.json
cat parity-metrics.json
