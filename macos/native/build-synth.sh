#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
test "$(uname -m)" = arm64
mkdir -p bin
# Development helper linked to the installed native Homebrew FluidSynth library.
clang++ -std=c++17 -O2 -Wall -Wextra synth.cpp $(pkg-config --cflags --libs fluidsynth) -o bin/studio-synth
test "$(lipo -archs bin/studio-synth)" = arm64
otool -L bin/studio-synth
