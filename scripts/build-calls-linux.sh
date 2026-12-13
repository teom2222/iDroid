#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Builds the calls' bridge (guest/calls) on Linux, without a Mac or Apple's SDK, the way
# scripts/build-statusd-linux.sh builds the status bar daemon: arm64 code with chained
# fixups whose header is then named arm64e, bound to the hand-written stubs in
# guest/calls/stubs, ad hoc signed with ldid. Output, laid out as the APK carries it:
#   build/guest-calls/assets/daemons/idroid-calls           (the CallKit provider, /usr/libexec)
#   build/guest-calls/assets/calls/DailyCalls.app/          (the hidden app iOS opens to call)
set -eu
cd "$(dirname "$0")/.."
CLANG=${CLANG:-$(command -v clang-18 || command -v clang)}
LLD=${LLD:-$(command -v ld64.lld-18 || command -v ld64.lld || true)}
LDID=${LDID:-$(command -v ldid || true)}
[ -n "$LDID" ] || { echo "build-calls-linux.sh: needs ldid (LDID=PATH)" >&2; exit 1; }
S=guest/calls
O=build/guest-calls
rm -rf "$O" && mkdir -p "$O/assets/daemons" "$O/assets/calls/DailyCalls.app"
arm64e() {
  python3 - "$1" <<'PY'
import struct, sys
with open(sys.argv[1], "r+b") as f:
    if struct.unpack("<III", f.read(12)) != (0xFEEDFACF, 0x0100000C, 0):
        sys.exit("not the arm64 Mach-O ld64.lld writes")
    f.seek(8)
    f.write(struct.pack("<I", 0x80000002))
PY
}
build() {  # SOURCE OUTPUT
  "$CLANG" -target arm64-apple-ios16.0 -O2 -fno-objc-arc -fblocks -x objective-c -ffreestanding -nostdlibinc \
    -fno-stack-protector -Wno-objc-root-class -c "$1" -o "$2.o"
  "$LLD" -arch arm64 -platform_version ios 16.0 27.2 -fixup_chains -dead_strip -o "$2" "$2.o" "$S"/stubs/*.tbd
  rm -f "$2.o"
  arm64e "$2"
}
build "$S/idroid-calls.m" "$O/assets/daemons/idroid-calls"
"$LDID" -S"$S/entitlements.plist" -Idev.idroid.dailycalls "$O/assets/daemons/idroid-calls"
build "$S/app.m" "$O/assets/calls/DailyCalls.app/DailyCalls"
cp "$S/Info.plist" "$O/assets/calls/DailyCalls.app/Info.plist"
"$LDID" -S"$S/entitlements.plist" -Idev.idroid.dailycalls "$O/assets/calls/DailyCalls.app/DailyCalls"
find "$O/assets" -type f | xargs ls -l
