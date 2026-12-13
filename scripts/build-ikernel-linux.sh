#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Builds ikernel on Linux without the Android NDK: clang for aarch64 Linux, linked
# statically against glibc (Ubuntu's g++-aarch64-linux-gnu) instead of bionic. The few system
# calls glibc makes that an Android app's seccomp filter traps are answered as bionic would
# (kernel/linux/compat.cpp, scripts/patch-glibc-svc.py). Daily OS ships it beside the official
# libikernel.so, used while "Daily OS kernel" is on (Daily.ownKernel). Output:
#   build/ikernel-linux/lib/arm64-v8a/libikernel_daily.so
set -eu
cd "$(dirname "$0")/.."
CXX=${CXX:-clang++-18}
O=build/ikernel-linux
rm -rf "$O" && mkdir -p "$O/obj" "$O/lib/arm64-v8a"
FLAGS="--target=aarch64-linux-gnu --sysroot=/usr/aarch64-linux-gnu -std=c++20 -O2 -g0 -Wall -Wextra -Wno-unused-parameter \
  -fno-exceptions -fno-rtti -fno-stack-protector -U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=0 -ffixed-x18 -Ikernel"
for f in kernel/*.cpp kernel/linux/*.cpp kernel/entry.S; do
  $CXX $FLAGS -c "$f" -o "$O/obj/$(basename "$f").o" &
done
wait
for f in kernel/*.cpp kernel/linux/*.cpp kernel/entry.S; do [ -f "$O/obj/$(basename "$f").o" ] || { echo "build-ikernel-linux.sh: $f failed" >&2; exit 1; }; done
out="$O/lib/arm64-v8a/libikernel_daily.so"
aarch64-linux-gnu-g++ -static -o "$out" "$O"/obj/*.o -lpthread
aarch64-linux-gnu-strip "$out"
python3 scripts/patch-glibc-svc.py "$out"
ls -l "$out"
