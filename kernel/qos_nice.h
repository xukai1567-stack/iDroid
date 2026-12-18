// SPDX-License-Identifier: GPL-3.0-or-later

// Pure XNU QoS / Mach thread policy decoding and Linux nice delta mapping.
// Constants follow XNU bsd/pthread/{bsdthread,priority}_private.h and
// osfmk/mach/thread_policy{,_private}.h.
#pragma once
#include <cstdint>

namespace idroid::qos_nice {

enum : uint32_t {
  kQosUnspecified = 0, kQosMaintenance = 1, kQosBackground = 2, kQosUtility = 3,
  kQosDefault = 4, kQosUserInitiated = 5, kQosUserInteractive = 6, kQosLast = 7,
  kPrioOvercommitFlag = 0x80000000u, kPrioSchedPriFlag = 0x20000000u,
  kPrioCooperativeFlag = 0x08000000u, kPrioEventManagerFlag = 0x02000000u,
  kPrioOverrideQosFlag = 0x00800000u, kPrioValidQosClassMask = 0x00003f00u,
  kPrioQosClassShift = 8, kPrioOverrideQosMask = 0x003fc000u, kPrioQosOverrideShift = 14,
  kPrioRelpriMask = 0x000000ffu,
  kPthreadStartSetSched = 0x02000000u, kPthreadStartQosClass = 0x08000000u,
  kPthreadStartQosMask = 0x00ffffffu,
  kStateQosMask = 0x7u, kStateRealtimeBit = 0x10u, kStateBackgroundBit = 0x20u,
  kPolicyStandard = 1, kPolicyTimeConstraint = 2, kPolicyPrecedence = 3, kPolicyAffinity = 4,
  kPolicyBackground = 5, kPolicyLatencyQos = 7, kPolicyThroughputQos = 8, kPolicyQos = 9,
  kPolicyTimeConstraintWithPriority = 10, kThreadPolicyStateMax = 16,
};
enum : uint64_t {
  kCtlSetSelf = 0x100, kCtlQosMaxParallelism = 0x800,
  kSetSelfQosFlag = 0x01, kSetSelfVoucherFlag = 0x02, kSetSelfFixedPriorityFlag = 0x04,
  kSetSelfTimeshareFlag = 0x08, kSetSelfQosOverrideFlag = 0x40,
};
// Deltas relative to base nice (0 on Android); host display/touch/audio stay at -8.
inline constexpr int kNiceRealtime = -6, kNiceUserInteractive = -4, kNiceUserInitiated = -2;
inline constexpr int kNiceDefault = 0, kNiceUtility = 2, kNiceBackground = 6;
inline constexpr int kGuestNiceFloor = -7;
inline constexpr int kMinRelpri = -15, kDarwinEinval = 22;
inline constexpr int32_t kPolicyDarwinBg = 0x1000, kKernSuccess = 0, kKernInvalidArgument = 4;

enum class PolicyOp : uint8_t { kNoop = 0, kSetRealtime, kResetStandard, kSetFixed, kSetQos, kSetBackground };
struct PolicyAction { int32_t kr = kKernSuccess; PolicyOp op = PolicyOp::kNoop; uint32_t value = 0; };
struct DecodedPriority { uint32_t qos = 0, override_qos = 0; int relpri = 0; bool relpri_valid = false, has_override_bits = false; };
struct WorkqRequestQos { uint32_t upcall_qos = kQosDefault, sched_qos = kQosDefault; };
struct SetSelfAction { int err = 0; uint32_t qos = 0; bool update_qos = false, clear_rt = false, opt_out_qos = false; };

constexpr int clamp_nice(int v) { return v < -20 ? -20 : (v > 19 ? 19 : v); }
// Keep guest boosts strictly behind host display/touch/audio (-8) even when base_nice < 0;
// when base_nice is already at or below kGuestNiceFloor, cap boosts at base_nice so higher
// QoS never goes below default while positive demotions still raise nice.
constexpr int target_nice(int base_nice, int min_nice, int delta) {
  const int base = clamp_nice(base_nice);
  int target = clamp_nice(base + delta);
  const int floor = base < kGuestNiceFloor ? base : kGuestNiceFloor;
  if (target < floor) target = floor;
  if (target < min_nice) target = min_nice;
  return clamp_nice(target);
}
constexpr int nice_for_qos(uint32_t qos) {
  return qos == kQosMaintenance || qos == kQosBackground ? kNiceBackground
         : qos == kQosUtility ? kNiceUtility
         : qos == kQosUserInitiated ? kNiceUserInitiated
         : qos == kQosUserInteractive ? kNiceUserInteractive : kNiceDefault;
}
constexpr uint32_t pack_state(uint32_t qos, bool rt, bool bg) {
  return (qos < kQosLast ? qos : 0u) | (rt ? kStateRealtimeBit : 0u) | (bg ? kStateBackgroundBit : 0u);
}
constexpr int effective_nice_delta(uint32_t st) {
  return (st & kStateBackgroundBit) ? kNiceBackground
         : (st & kStateRealtimeBit) ? kNiceRealtime : nice_for_qos(st & kStateQosMask);
}
constexpr uint32_t apply_policy_state(uint32_t st, PolicyAction act) {
  switch (act.op) {
    case PolicyOp::kSetRealtime: return st | kStateRealtimeBit;
    case PolicyOp::kResetStandard: return st & ~kStateRealtimeBit;
    case PolicyOp::kSetFixed: return st & ~(kStateRealtimeBit | kStateQosMask);
    case PolicyOp::kSetQos: return (st & ~kStateQosMask) | (act.value < kQosLast ? act.value : 0u);
    case PolicyOp::kSetBackground: return act.value ? (st | kStateBackgroundBit) : (st & ~kStateBackgroundBit);
    default: return st;
  }
}
constexpr uint32_t apply_set_self_state(uint32_t st, SetSelfAction act) {
  if (act.update_qos) st = (st & ~kStateQosMask) | (act.qos < kQosLast ? act.qos : 0u);
  if (act.clear_rt) st &= ~(kStateRealtimeBit | (act.opt_out_qos ? kStateQosMask : 0u));
  return st;
}

inline DecodedPriority decode_pthread_priority(uint64_t pp) {
  DecodedPriority out{};
  const uint32_t p = static_cast<uint32_t>(pp);
  if (p & (kPrioSchedPriFlag | kPrioEventManagerFlag)) return out;
  if (const uint32_t qb = (p & kPrioValidQosClassMask) >> kPrioQosClassShift) {
    out.qos = static_cast<uint32_t>(__builtin_ctz(qb)) + 1u;
    out.relpri = static_cast<int>(static_cast<int8_t>(p & kPrioRelpriMask)) + 1;
    out.relpri_valid = out.relpri <= 0 && out.relpri >= kMinRelpri;
  }
  if (p & kPrioOverrideQosFlag) {
    if (const uint32_t ob = (p & kPrioOverrideQosMask) >> kPrioQosOverrideShift) {
      out.has_override_bits = true;
      const uint32_t oq = static_cast<uint32_t>(__builtin_ctz(ob)) + 1u;
      if (oq < kQosLast) out.override_qos = oq;
    }
  }
  return out;
}

inline WorkqRequestQos decode_workq_request_qos(uint64_t pp) {
  const DecodedPriority d = decode_pthread_priority(pp);
  const uint32_t base = d.qos ? d.qos : kQosDefault;
  return {base, d.override_qos > base ? d.override_qos : base};
}

inline SetSelfAction decode_bsdthread_set_self(uint64_t priority, uint64_t flags) {
  SetSelfAction act{};
  if (flags & (kSetSelfQosFlag | kSetSelfQosOverrideFlag)) {
    if (!(flags & kSetSelfQosFlag)) return {kDarwinEinval};
    const DecodedPriority d = decode_pthread_priority(priority);
    if (!d.qos || !d.relpri_valid) return {kDarwinEinval};
    uint32_t eff = d.qos;
    if (flags & kSetSelfQosOverrideFlag) {
      if (!d.override_qos) return {kDarwinEinval};
      if (d.override_qos > eff) eff = d.override_qos;
    } else if (d.has_override_bits) return {kDarwinEinval};
    act.update_qos = true;
    act.qos = eff;
  }
  if (flags & kSetSelfFixedPriorityFlag) act.clear_rt = act.opt_out_qos = true;
  else if (flags & kSetSelfTimeshareFlag) act.clear_rt = true;
  return act;
}

inline PolicyAction decode_thread_policy_set(uint32_t flavor, uint32_t count, const int32_t* words) {
  if (count > 0 && !words) return {kKernInvalidArgument};
  switch (flavor) {
    case kPolicyStandard:  // THREAD_STANDARD_POLICY (0) / THREAD_EXTENDED_POLICY (1)
      return {kKernSuccess, (count == 0 || words[0] != 0) ? PolicyOp::kResetStandard : PolicyOp::kSetFixed};
    case kPolicyTimeConstraint:
    case kPolicyTimeConstraintWithPriority: {
      const uint32_t need = flavor == kPolicyTimeConstraint ? 4u : 5u;
      return (count < need || static_cast<uint32_t>(words[2]) < static_cast<uint32_t>(words[1]))
                 ? PolicyAction{kKernInvalidArgument} : PolicyAction{kKernSuccess, PolicyOp::kSetRealtime};
    }
    case kPolicyBackground:
      return count < 1 ? PolicyAction{kKernInvalidArgument}
                       : PolicyAction{kKernSuccess, PolicyOp::kSetBackground, words[0] == kPolicyDarwinBg ? 1u : 0u};
    case kPolicyQos:
      return (count < 2 || words[0] < 0 || words[0] >= static_cast<int32_t>(kQosLast) ||
              words[1] > 0 || words[1] < kMinRelpri || (words[0] == 0 && words[1] != 0))
                 ? PolicyAction{kKernInvalidArgument}
                 : PolicyAction{kKernSuccess, PolicyOp::kSetQos, static_cast<uint32_t>(words[0])};
    case kPolicyPrecedence: case kPolicyAffinity: case kPolicyLatencyQos: case kPolicyThroughputQos:
      return count < 1 ? PolicyAction{kKernInvalidArgument} : PolicyAction{};
    default: return {};
  }
}

}  // namespace idroid::qos_nice
