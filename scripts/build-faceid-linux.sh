#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Builds Face ID's SpringBoard library (guest/faceid) on Linux, without a Mac or Apple's SDK,
# as scripts/build-statusd-linux.sh builds the status bar daemon: arm64 code with chained
# fixups whose header is then named arm64e, bound to the hand-written stubs in
# guest/faceid/stubs, ad hoc signed with ldid. Output (the app copies assets/daemons/ to the
# root's /usr/libexec, and GuestFiles.faceId names it in SpringBoard's job):
#   build/guest-faceid/assets/daemons/idroid-faceid.dylib
set -eu
cd "$(dirname "$0")/.."
CLANG=${CLANG:-$(command -v clang-18 || command -v clang)}
LLD=${LLD:-$(command -v ld64.lld-18 || command -v ld64.lld || true)}
LDID=${LDID:-$(command -v ldid || true)}
[ -n "$LDID" ] || { echo "build-faceid-linux.sh: needs ldid (LDID=PATH)" >&2; exit 1; }
S=guest/faceid
O=build/guest-faceid
rm -rf "$O" && mkdir -p "$O/assets/daemons"
out="$O/assets/daemons/idroid-faceid.dylib"
"$CLANG" -target arm64-apple-ios16.0 -O2 -Wall -Wextra -ffreestanding -nostdlibinc -fno-stack-protector \
  -c "$S/idroid-faceid.c" -o "$O/idroid-faceid.o"
"$LLD" -arch arm64 -platform_version ios 16.0 27.2 -dylib -fixup_chains -dead_strip \
  -install_name /usr/libexec/idroid-faceid.dylib \
  -o "$out" "$O/idroid-faceid.o" "$S/stubs/libSystem.tbd" "$S/stubs/libobjc.tbd"
rm -f "$O/idroid-faceid.o"
python3 - "$out" <<'PY'
import struct, sys
with open(sys.argv[1], "r+b") as f:
    if struct.unpack("<IIII", f.read(16)) != (0xFEEDFACF, 0x0100000C, 0, 6):
        sys.exit("not the arm64 dylib ld64.lld writes")
    f.seek(8)
    f.write(struct.pack("<I", 0x80000002))
PY
"$LDID" -S "$out"
ls -l "$out"
