#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
# For ikernel linked statically against glibc (scripts/build-ikernel-linux.sh): glibc's own
# start-up registers a robust futex list (set_robust_list) and restartable sequences (rseq)
# for each thread, and tries faccessat2 before faccessat. An Android app's seccomp filter
# traps all three (bionic makes none of them), so the process would die. Each `svc #0` whose
# system call number, set by a `mov x8/w8, #imm` shortly before it, is one of those becomes
# `mov x0, #-ENOSYS`: glibc then goes on without them, as on a kernel that lacks them.
import struct, sys

BLOCKED = {99: "set_robust_list", 293: "rseq", 439: "faccessat2"}
SVC0 = 0xD4000001
MOVN_X0_37 = 0x928004A0  # mov x0, #-38 (ENOSYS)

def text_ranges(data):
    shoff, = struct.unpack_from("<Q", data, 0x28)
    shentsize, shnum, shstrndx = struct.unpack_from("<HHH", data, 0x3A)
    for i in range(shnum):
        name, typ, flags, addr, off, size = struct.unpack_from("<IIQQQQ", data, shoff + i * shentsize)
        if flags & 0x4:  # SHF_EXECINSTR
            yield off, size

def mov_imm(insn):
    # movz w8/x8, #imm16 (shift 0)
    if (insn & 0x7FE0001F) == 0x52800008:
        return (insn >> 5) & 0xFFFF
    return None

data = bytearray(open(sys.argv[1], "rb").read())
patched = {}
for off, size in text_ranges(data):
    for p in range(off, off + size - 3, 4):
        if struct.unpack_from("<I", data, p)[0] != SVC0:
            continue
        for back in range(1, 9):
            q = p - 4 * back
            if q < off:
                break
            insn = struct.unpack_from("<I", data, q)[0]
            if (insn & 0x1F) == 8 and ((insn >> 24) & 0x1F) in (0x12, 0x11, 0x0B, 0x0A, 0x18) and mov_imm(insn) is None:
                break  # x8 set some other way: leave it
            n = mov_imm(insn)
            if n is not None:
                if n in BLOCKED:
                    struct.pack_into("<I", data, p, MOVN_X0_37)
                    patched[BLOCKED[n]] = patched.get(BLOCKED[n], 0) + 1
                break
open(sys.argv[1], "wb").write(data)
print("patched:", patched)
missing = {"set_robust_list", "rseq"} - set(patched)
if missing:
    sys.exit("expected to patch " + ", ".join(sorted(missing)))
