// SPDX-License-Identifier: GPL-3.0-or-later AND BSD-2-Clause-Patent

// AppleCredentialManager in software: the user client that LocalAuthentication, coreauthd
// and Settings (Face ID & Passcode) open to make credential contexts. The phone has it in
// the SEP; without it every ACMContextCreate fails with -5 and Settings stops at "Failed to
// create extractable password". Ported from MinimalAppleACM (docs/third-party), which keeps
// policy evaluation fail-closed: nothing here says a passcode or a face matched.
#pragma once
#include <cstddef>
#include <cstdint>

namespace idroid::acm {

// Maps the contexts' table in kernel memory every process shares (call once, first process).
void init();

// The user client's methods. Returns an IOReturn. in/out: selector 0's structures;
// *out_size is the room on entry and what was written on return.
int32_t method(uint32_t selector, const uint8_t* in, size_t in_size, uint8_t* out, size_t* out_size,
               uint64_t* scalar_out, uint32_t scalar_out_count);

}  // namespace idroid::acm
