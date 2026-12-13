#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Builds the camera provider (guest/camera) on Linux, without a Mac or Apple's SDK, the way
# scripts/build-calls-linux.sh builds the calls' bridge: arm64 code with chained fixups whose
# header is then named arm64e, bound to the hand-written stubs in guest/camera/stubs, ad hoc
# signed with ldid. The Mac build is scripts/build-camera.sh; this one is the Daily OS
# provider the app uses when "iOS camera at 60 fps" is on (GuestFiles.camera). Output:
#   build/guest-camera/assets/camera-daily/ISP.mediacapture
set -eu
cd "$(dirname "$0")/.."
CLANG=${CLANG:-$(command -v clang-18 || command -v clang)}
LLD=${LLD:-$(command -v ld64.lld-18 || command -v ld64.lld || true)}
LDID=${LDID:-$(command -v ldid || true)}
[ -n "$LDID" ] || { echo "build-camera-linux.sh: needs ldid (LDID=PATH)" >&2; exit 1; }
S=guest/camera
O=build/guest-camera
rm -rf "$O" && mkdir -p "$O/assets/camera-daily"
out="$O/assets/camera-daily/ISP.mediacapture"
for f in provider preview-layer; do
  "$CLANG" -target arm64-apple-ios16.0 -O2 -fno-objc-arc -fblocks -x objective-c -ffreestanding -nostdlibinc \
    -fno-stack-protector -Wno-objc-root-class -c "$S/$f.m" -o "$O/$f.o"
done
# Core Media's capture classes and CMCapture's sample copy are looked up when the provider
# loads (cameracaptured has those frameworks in already), as the Mac build does (-U).
"$LLD" -arch arm64 -platform_version ios 16.0 27.2 -dylib -fixup_chains -dead_strip \
  -install_name /System/Library/MediaCapture/ISP.mediacapture \
  -U _FigCaptureDeviceGetClassID -U _FigCaptureStreamGetClassID -U _BWCMSampleBufferCreateCopyWithNewPixelBuffer \
  -o "$out" "$O/provider.o" "$O/preview-layer.o" "$S"/stubs/*.tbd
rm -f "$O"/*.o
python3 - "$out" <<'PY'
import struct, sys
with open(sys.argv[1], "r+b") as f:
    if struct.unpack("<III", f.read(12)) != (0xFEEDFACF, 0x0100000C, 0):
        sys.exit("not the arm64 Mach-O ld64.lld writes")
    f.seek(8)
    f.write(struct.pack("<I", 0x80000002))
    # Names looked up at load time (-U above) leave undefined symbols: no MH_NOUNDEFS.
    f.seek(24)
    flags = struct.unpack("<I", f.read(4))[0]
    f.seek(24)
    f.write(struct.pack("<I", flags & ~0x1))
PY
"$LDID" -S "$out"
ls -l "$out"
