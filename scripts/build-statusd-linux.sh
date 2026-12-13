#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Builds the status bar daemon (guest/statusd) on Linux, without a Mac or Apple's SDK, into
# build/guest-statusd/idroid-statusd: an arm64e iOS executable, ad hoc signed with its
# entitlements. Needs clang and ld64.lld (LLVM 15 or newer; CLANG= and LLD= name others) and
# ldid (LDID=, or on PATH; github.com/ProcursusTeam/ldid builds with libplist and libcrypto).
#
# ld64.lld writes arm64e code with classic binding opcodes, which dyld refuses in an arm64e
# process; so the code is built for arm64 with chained fixups (DYLD_CHAINED_PTR_64, which
# has no pointer authentication to strip) and the header's CPU subtype is made arm64e
# (CPU_SUBTYPE_ARM64E with the pointer authentication ABI bit, 0x80000002) before signing.
# The libraries it binds to are named by the stubs in guest/statusd/stubs (written by hand).
# The APK carries it under assets/daemons/ (build/guest-statusd/assets), and the app puts
# it in the root's /usr/libexec at every boot (GuestFiles).
set -eu
cd "$(dirname "$0")/.."
CLANG=${CLANG:-$(command -v clang-18 || command -v clang)}
LLD=${LLD:-$(command -v ld64.lld-18 || command -v ld64.lld || true)}
LDID=${LDID:-$(command -v ldid || true)}
[ -n "$LDID" ] || { echo "build-statusd-linux.sh: needs ldid (LDID=PATH)" >&2; exit 1; }
S=guest/statusd
O=build/guest-statusd
mkdir -p "$O"
"$CLANG" -target arm64-apple-ios16.0 -O2 -Wall -Wextra -ffreestanding -nostdlibinc -fno-stack-protector \
  -c "$S/idroid-statusd.c" -o "$O/idroid-statusd.o"
"$LLD" -arch arm64 -platform_version ios 16.0 27.2 -fixup_chains -dead_strip -o "$O/idroid-statusd" \
  "$O/idroid-statusd.o" "$S/stubs/libSystem.tbd" "$S/stubs/libobjc.tbd" "$S/stubs/CoreFoundation.tbd"
python3 - "$O/idroid-statusd" <<'EOF'
import struct, sys
with open(sys.argv[1], "r+b") as f:
    if struct.unpack("<III", f.read(12)) != (0xFEEDFACF, 0x0100000C, 0):
        sys.exit("not the arm64 Mach-O ld64.lld writes")
    f.seek(8)
    f.write(struct.pack("<I", 0x80000002))
EOF
"$LDID" -S"$S/entitlements.plist" -Idev.idroid.statusd "$O/idroid-statusd"
rm -f "$O/idroid-statusd.o"
# For the APK: build/guest-statusd/assets/daemons/idroid-statusd (the app copies assets/daemons/ to /usr/libexec)
mkdir -p "$O/assets/daemons" && cp "$O/idroid-statusd" "$O/assets/daemons/"
ls -l "$O/idroid-statusd"
