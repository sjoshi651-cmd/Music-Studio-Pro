#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
test "$(uname -m)" = arm64
mkdir -p bin
# Direct shared-library linkage avoids private pkg-config dependencies
# (readline.pc may reside in a keg-only Homebrew prefix).
prefix="$(brew --prefix fluidsynth)"
test -f "$prefix/include/fluidsynth.h"
test -f "$prefix/lib/libfluidsynth.dylib"
clang++ -std=c++17 -O2 -Wall -Wextra -I"$prefix/include" synth.cpp -L"$prefix/lib" -Wl,-rpath,"$prefix/lib" -lfluidsynth -o bin/studio-synth
test "$(lipo -archs bin/studio-synth)" = arm64
otool -L bin/studio-synth
