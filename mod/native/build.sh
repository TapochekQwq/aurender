#!/bin/sh
# Builds the Windows sound helper into the mod's resources (needs mingw-w64: g++-mingw-w64-x86-64-posix on Debian/Ubuntu).
# On Windows with MSVC instead: cl /O2 /EHsc /std:c++17 aurender-audio.cpp ole32.lib mmdevapi.lib uuid.lib  (then copy the exe).
set -e
cd "$(dirname "$0")"
x86_64-w64-mingw32-g++-posix -O2 -std=c++17 -static -static-libgcc -static-libstdc++ -Wall \
  -o ../src/main/resources/aurender-audio.exe aurender-audio.cpp -lole32 -lmmdevapi -luuid
