// SPDX-License-Identifier: GPL-3.0-or-later AND BSD-2-Clause-Patent
//
// Ported from MinimalAppleACM (https://github.com/TongHuaQWQ/MinimalAppleACM):
// Copyright (c) 2026, MinimalAppleACM contributors. All rights reserved.
// Distributed under BSD-2-Clause-Patent; its full text is in
// docs/third-party/MinimalAppleACM-LICENSE.txt. Changes for Daily OS: one table in the
// kernel memory every guest process shares (contexts are created by one process and
// handed to another by their external form), no audit table.

#include "acm.h"

#include <cstring>

#include "shm.h"

namespace idroid::acm {
namespace {

constexpr int32_t kIOReturnBadArgument = static_cast<int32_t>(0xe00002c2);
constexpr int32_t kIOReturnUnsupported = static_cast<int32_t>(0xe00002c7);
constexpr int32_t kIOReturnNotFound = static_cast<int32_t>(0xe00002f0);
constexpr int32_t kIOReturnNoMemory = static_cast<int32_t>(0xe00002bd);

enum : uint8_t {
  kCreateLegacy = 0x01,
  kDelete = 0x02,
  kVerifyPolicy = 0x03,
  kContainsCredType = 0x04,
  kRemoveCredByType = 0x09,
  kCreateExtLegacy = 0x12,
  kActivate = 0x13,
  kFeatureProbe = 0x16,
  kGetEnvVar = 0x19,
  kCreate = 0x24,
  kCreateExtForm = 0x25,
  kSetData = 0x28,
  kGetData = 0x29,
  kSetEnvVar = 0x2c,
  kCreateFlags = 0x34,
};

enum Status { kOk = 0, kInvalid = -1, kNoMem = -2, kNotFound = -3, kNotSupported = -5 };

constexpr size_t kHdr = 8, kHandle = 16, kMinCmd = 8, kMaxCmd = 16384;
constexpr uint32_t kContexts = 256, kSlots = 8, kSlotLen = 256, kEnvVars = 16, kEnvLen = 128;
constexpr uint32_t kPoolInfoVar = 69;

struct Slot {
  uint32_t type, len;
  uint8_t bytes[kSlotLen];
  bool used;
};
struct Context {
  uint64_t id;
  uint8_t handle[kHandle];
  uint32_t creds;  // credential types present, a bit each
  bool used;
  Slot data[kSlots];
};
struct Env {
  uint32_t id, len;
  uint8_t bytes[kEnvLen];
  bool used;
};
struct Table {
  shm::Lock lock;
  uint64_t next_id;
  Context ctx[kContexts];
  Env env[kEnvVars];
};
Table* g;

uint32_t rd32(const uint8_t* p) { uint32_t v; memcpy(&v, p, 4); return v; }
void wr16(uint8_t* p, uint16_t v) { memcpy(p, &v, 2); }
void wr32(uint8_t* p, uint32_t v) { memcpy(p, &v, 4); }

Context* find(const uint8_t* h) {
  for (auto& c : g->ctx)
    if (c.used && !memcmp(c.handle, h, kHandle)) return &c;
  return nullptr;
}

bool create(uint8_t* handle) {
  for (auto& c : g->ctx) {
    if (c.used) continue;
    uint64_t id = ++g->next_id;
    memset(&c, 0, sizeof c);
    c.used = true;
    c.id = id;
    static const uint8_t kMagic[8] = {'D', 'O', 'S', 'A', 'C', 'M', 1, 0};
    memcpy(c.handle, kMagic, 8);
    memcpy(c.handle + 8, &id, 8);
    memcpy(handle, c.handle, kHandle);
    return true;
  }
  return false;
}

uint16_t active() {
  uint16_t n = 0;
  for (auto& c : g->ctx) n += c.used;
  return n;
}

int set_data(Context* c, uint32_t type, const uint8_t* b, uint32_t len) {
  if (len > kSlotLen) return kInvalid;
  Slot *have = nullptr, *free_slot = nullptr;
  for (auto& s : c->data) {
    if (s.used && s.type == type) { have = &s; break; }
    if (!s.used && !free_slot) free_slot = &s;
  }
  if (!len) {
    if (have) memset(have, 0, sizeof *have);
    return kOk;
  }
  Slot* t = have ? have : free_slot;
  if (!t) return kNoMem;
  memset(t->bytes, 0, sizeof t->bytes);
  t->used = true;
  t->type = type;
  t->len = len;
  memcpy(t->bytes, b, len);
  return kOk;
}

int get_data(Context* c, uint32_t type, uint32_t prop, bool size_only, uint8_t* out, size_t cap,
             size_t* n) {
  *n = 0;
  if (prop) return kNotFound;  // typed properties: a seed here crashes coreauthd's decoding
  Slot* s = nullptr;
  for (auto& x : c->data)
    if (x.used && x.type == type) s = &x;
  if (!s) {
    // Only types 13 and 14 (the credential encoding seeds) are made on first read.
    if (type != 13 && type != 14) return kNotFound;
    uint8_t seed[32];
    uint64_t mix = (c->id * 0x9e3779b97f4a7c15ull) ^ (uint64_t{type} << 16) ^ 0x554b4501ull;
    for (size_t i = 0; i < sizeof seed; ++i) {
      mix ^= mix >> 12;
      mix ^= mix << 25;
      mix ^= mix >> 27;
      uint8_t b = static_cast<uint8_t>((mix * 0x2545f4914f6cdd1dull) >> 56);
      seed[i] = b ? b : static_cast<uint8_t>(i + 1);
    }
    if (int r = set_data(c, type, seed, sizeof seed)) return r;
    for (auto& x : c->data)
      if (x.used && x.type == type) s = &x;
    if (!s) return kNoMem;
  }
  if (size_only) {
    if (cap < 4) return kInvalid;
    wr32(out, s->len);
    *n = 4;
    return kOk;
  }
  *n = s->len < cap ? s->len : cap;
  memcpy(out, s->bytes, *n);
  return kOk;
}

int env_get(uint32_t id, uint8_t* out, size_t cap, size_t* n) {
  *n = 0;
  if (id == kPoolInfoVar) {
    if (cap < 26) return kInvalid;
    memset(out, 0, 26);
    wr16(out, kContexts);
    wr16(out + 2, kContexts * 3 / 4);
    wr16(out + 4, active());
    wr16(out + 6, active());
    *n = 26;
    return kOk;
  }
  for (auto& e : g->env)
    if (e.used && e.id == id) {
      *n = e.len < cap ? e.len : cap;
      memcpy(out, e.bytes, *n);
      return kOk;
    }
  return kNotFound;
}

int env_set(uint32_t id, const uint8_t* b, size_t len) {
  if (len > kEnvLen) return kInvalid;
  Env* t = nullptr;
  for (auto& e : g->env) {
    if (e.used && e.id == id) { t = &e; break; }
    if (!e.used && !t) t = &e;
  }
  if (!t) return kNoMem;
  t->used = true;
  t->id = id;
  t->len = static_cast<uint32_t>(len);
  memcpy(t->bytes, b, len);
  return kOk;
}

int perform(const uint8_t* p, size_t in, uint8_t* out, size_t cap, size_t* n) {
  *n = 0;
  const uint8_t cmd = p[4];
  const uint8_t* handle = p + kHdr;
  const bool has_handle = in >= kHdr + kHandle;
  switch (cmd) {
    case kFeatureProbe:
      if (cap < 1) return kInvalid;
      out[0] = 0;
      *n = 1;
      return kOk;
    case kCreate:
    case kCreateFlags:
    case kCreateLegacy: {
      const size_t size = cmd == kCreateLegacy ? 17 : 21;
      if (cap < size) return kInvalid;
      uint8_t r[21] = {};
      if (!create(r)) return kNoMem;
      if (cmd != kCreateLegacy) r[17] = 1;  // generation
      memcpy(out, r, size);
      *n = size;
      return kOk;
    }
    case kDelete:
      if (!has_handle) return kInvalid;
      if (Context* c = find(handle)) memset(c, 0, sizeof *c);
      return kOk;
    case kActivate:
      if (!has_handle) return kInvalid;
      return find(handle) ? kOk : kNotFound;
    case kVerifyPolicy: {
      // Fail-closed: not satisfied, one leaf credential required (the passcode prompt).
      if (!has_handle || cap < 20) return kInvalid;
      if (!find(handle)) return kNotFound;
      memset(out, 0, 20);
      out[4] = 1;
      *n = 20;
      return kOk;
    }
    case kContainsCredType: {
      if (in < 32 || cap < 4) return kInvalid;
      Context* c = find(handle);
      if (!c) return kNotFound;
      uint32_t t = rd32(p + 24);
      wr32(out, t < 32 && (c->creds & (1u << t)) ? 1 : 0);
      *n = 4;
      return kOk;
    }
    case kRemoveCredByType: {
      if (in < 32) return kInvalid;
      Context* c = find(handle);
      if (!c) return kNotFound;
      uint32_t t = rd32(p + 24);
      if (t < 32) c->creds &= ~(1u << t);
      return kOk;
    }
    case kSetData: {
      if (in < 32) return kInvalid;
      Context* c = find(handle);
      if (!c) return kNotFound;
      uint32_t len = rd32(p + 28);
      if (32 + size_t{len} > in) return kInvalid;
      return set_data(c, rd32(p + 24), p + 32, len);
    }
    case kCreateExtForm:
    case kCreateExtLegacy: {
      const size_t size = cmd == kCreateExtForm ? 9 : 5;
      if (!has_handle || cap < size) return kInvalid;
      if (!find(handle)) return kNotFound;
      uint8_t r[9] = {};
      wr32(r, 1);
      if (cmd == kCreateExtForm) wr32(r + 5, 1);
      memcpy(out, r, size);
      *n = size;
      return kOk;
    }
    case kGetData: {
      if (in < 29 || !cap) return kInvalid;
      Context* c = find(handle);
      if (!c) return kNotFound;
      uint32_t raw = rd32(p + 24);
      return get_data(c, raw & 0xffff, raw >> 16, p[28] != 0, out, cap, n);
    }
    case kGetEnvVar:
      if (in < 12 || !cap) return kInvalid;
      return env_get(rd32(p + 8), out, cap, n);
    case kSetEnvVar:
      if (in < 12) return kInvalid;
      return env_set(rd32(p + 8), p + 12, in - 12);
    default:
      return kNotSupported;
  }
}

}  // namespace

void init() {
  g = shm::make<Table>();
}

int32_t method(uint32_t selector, const uint8_t* in, size_t in_size, uint8_t* out, size_t* out_size,
               uint64_t* scalar_out, uint32_t scalar_out_count) {
  if (selector == 1 || selector == 2) {  // extDoubleClick, extGetLoggingLevel: 0
    if (scalar_out_count < 1) return kIOReturnBadArgument;
    scalar_out[0] = 0;
    *out_size = 0;
    return 0;
  }
  if (selector != 0) return kIOReturnUnsupported;
  if (!in || in_size < kMinCmd || in_size > kMaxCmd) return kIOReturnBadArgument;
  size_t n = 0;
  int r;
  {
    shm::Hold hold(g->lock);
    r = perform(in, in_size, out, out ? *out_size : 0, &n);
  }
  *out_size = r == kOk ? n : 0;
  switch (r) {
    case kOk: return 0;
    case kNotFound: return kIOReturnNotFound;
    case kNoMem: return kIOReturnNoMemory;
    case kInvalid: return kIOReturnBadArgument;
    default: return kIOReturnUnsupported;
  }
}

}  // namespace idroid::acm
