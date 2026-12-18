// SPDX-License-Identifier: GPL-3.0-or-later

// Host test of QoS/policy decoding and Linux nice delta mapping (kernel/qos_nice.h).
#include <cstdint>
#include <cstdio>
#include "../../kernel/qos_nice.h"

namespace qn = idroid::qos_nice;
namespace {
int failures = 0;
void check(bool ok, const char* what) { printf("%s %s\n", ok ? "ok  " : "FAIL", what); failures += !ok; }
constexpr uint32_t make_pp(uint32_t qos, int relpri = 0, uint32_t flags = 0, uint32_t ovr = 0) {
  uint32_t pp = flags;
  if (qos >= 1 && qos < qn::kQosLast)
    pp |= (1u << (qn::kPrioQosClassShift + qos - 1)) |
          (static_cast<uint32_t>(static_cast<uint8_t>(relpri - 1)) & qn::kPrioRelpriMask);
  if (ovr >= 1 && ovr < qn::kQosLast)
    pp |= (1u << (qn::kPrioQosOverrideShift + ovr - 1)) | qn::kPrioOverrideQosFlag;
  return pp;
}
}  // namespace

int main() {
  // 1. QoS class -> nice mapping (all 6 classes + 0/invalid) and strict priority order.
  constexpr struct { uint32_t qos; int want; } kMap[] = {
      {0, 0}, {1, 6}, {2, 6}, {3, 2}, {4, 0}, {5, -2}, {6, -4}, {7, 0}, {99, 0}, {~0u, 0},
  };
  bool map_ok = true;
  for (const auto& c : kMap) map_ok &= qn::nice_for_qos(c.qos) == c.want;
  check(map_ok && -8 < qn::kNiceRealtime && qn::kNiceRealtime < qn::kNiceUserInteractive &&
            qn::kNiceUserInteractive < qn::kNiceUserInitiated && qn::kNiceUserInitiated < qn::kNiceDefault &&
            qn::kNiceDefault < qn::kNiceUtility && qn::kNiceUtility < qn::kNiceBackground &&
            qn::clamp_nice(-25) == -20 && qn::clamp_nice(25) == 19,
        "nice_for_qos maps classes 1..6 and 0/invalid with strict order -8<-6<-4<-2<0<+2<+6");

  // 2. pthread_priority_t decoding: classes, relpri bounds, flags, override, special bits.
  bool pp_ok = true;
  for (uint32_t q = 1; q <= 6; ++q) {
    const auto d = qn::decode_pthread_priority(make_pp(q, -5, qn::kPrioOvercommitFlag | qn::kPrioCooperativeFlag));
    pp_ok &= (d.qos == q && d.relpri == -5 && d.relpri_valid && d.override_qos == 0);
  }
  const auto ovr = qn::decode_pthread_priority(make_pp(3, 0, qn::kPrioCooperativeFlag, 6));
  const auto ovr_oob = qn::decode_pthread_priority(make_pp(3, 0) | qn::kPrioOverrideQosFlag | (1u << 20));
  check(pp_ok && qn::decode_pthread_priority(make_pp(6, 0)).relpri_valid &&
            qn::decode_pthread_priority(make_pp(6, -15)).relpri_valid &&
            !qn::decode_pthread_priority(make_pp(6, -16)).relpri_valid &&
            !qn::decode_pthread_priority(1u << (8 + 5)).relpri_valid &&
            qn::decode_pthread_priority(qn::kPrioSchedPriFlag | make_pp(6, 0)).qos == 0 &&
            qn::decode_pthread_priority(qn::kPrioEventManagerFlag | make_pp(6, 0)).qos == 0 &&
            qn::decode_pthread_priority(qn::kPthreadStartQosMask & make_pp(6, 0)).qos == 6 &&
            ovr.qos == 3 && ovr.override_qos == 6 && ovr_oob.has_override_bits && ovr_oob.override_qos == 0,
        "decode_pthread_priority handles QoS 1..6, relpri [-15, 0], flags, override, SCHED_PRI/EVENT_MANAGER");

  // 3. bsdthread_ctl SET_SELF decoding and combined state application.
  const auto ui = qn::decode_bsdthread_set_self(make_pp(6, 0), qn::kSetSelfQosFlag | qn::kSetSelfVoucherFlag);
  const auto o_up = qn::decode_bsdthread_set_self(make_pp(3, 0, qn::kPrioCooperativeFlag, 6), qn::kSetSelfQosFlag | qn::kSetSelfQosOverrideFlag);
  const auto o_lo = qn::decode_bsdthread_set_self(make_pp(5, 0, qn::kPrioCooperativeFlag, 2), qn::kSetSelfQosFlag | qn::kSetSelfQosOverrideFlag);
  const auto v_only = qn::decode_bsdthread_set_self(0, qn::kSetSelfVoucherFlag);
  const auto fp = qn::decode_bsdthread_set_self(make_pp(6, 0), qn::kSetSelfQosFlag | qn::kSetSelfFixedPriorityFlag);
  const auto ts = qn::decode_bsdthread_set_self(make_pp(6, 0), qn::kSetSelfQosFlag | qn::kSetSelfTimeshareFlag);
  const uint32_t rt_st = qn::pack_state(0, true, false);
  check(ui.err == 0 && ui.update_qos && ui.qos == 6 && o_up.qos == 6 && o_lo.qos == 5 &&
            v_only.err == 0 && !v_only.update_qos && !v_only.clear_rt &&
            qn::effective_nice_delta(qn::apply_set_self_state(rt_st, ts)) == -4 &&
            qn::effective_nice_delta(qn::apply_set_self_state(rt_st, fp)) == 0 &&
            qn::decode_bsdthread_set_self(0, qn::kSetSelfQosFlag).err == qn::kDarwinEinval &&
            qn::decode_bsdthread_set_self(make_pp(6, -16), qn::kSetSelfQosFlag).err == qn::kDarwinEinval &&
            qn::decode_bsdthread_set_self(make_pp(3, 0, 0, 6), qn::kSetSelfQosFlag).err == qn::kDarwinEinval &&
            qn::decode_bsdthread_set_self(make_pp(3, 0), qn::kSetSelfQosFlag | qn::kSetSelfQosOverrideFlag).err == qn::kDarwinEinval &&
            qn::decode_bsdthread_set_self(make_pp(3, 0, 0, 6), qn::kSetSelfQosOverrideFlag).err == qn::kDarwinEinval,
        "SET_SELF decodes QOS|VOUCHER/OVERRIDE/TIMESHARE/FIXEDPRI and rejects invalid/mismatched args");

  // 4. thread_policy_set decoding and state transitions (RT, standard, extended, QoS, BG, reuse).
  const int32_t tc_ok[4] = {0, 120000, 240000, 1}, tc_bad[4] = {0, 240000, 120000, 1};
  const int32_t tc_pri[5] = {0, 120000, 240000, 1, 97}, ext_ts[1] = {1}, ext_fp[1] = {0};
  const int32_t bg_on[1] = {qn::kPolicyDarwinBg}, bg_off[1] = {0};
  const int32_t qos_ui[2] = {6, 0}, qos_zero[2] = {0, 0}, qos_bad[2] = {0, -1}, qos_oob[2] = {7, 0};
  const auto a_rt = qn::decode_thread_policy_set(qn::kPolicyTimeConstraint, 4, tc_ok);
  const auto a_rt2 = qn::decode_thread_policy_set(qn::kPolicyTimeConstraintWithPriority, 5, tc_pri);
  const auto a_std = qn::decode_thread_policy_set(qn::kPolicyStandard, 0, nullptr);
  const auto a_ext_ts = qn::decode_thread_policy_set(qn::kPolicyStandard, 1, ext_ts);
  const auto a_ext_fp = qn::decode_thread_policy_set(qn::kPolicyStandard, 1, ext_fp);
  const auto a_qos = qn::decode_thread_policy_set(qn::kPolicyQos, 2, qos_ui);
  const auto a_bg1 = qn::decode_thread_policy_set(qn::kPolicyBackground, 1, bg_on);
  const auto a_bg0 = qn::decode_thread_policy_set(qn::kPolicyBackground, 1, bg_off);
  check(a_rt.op == qn::PolicyOp::kSetRealtime && a_rt2.op == qn::PolicyOp::kSetRealtime &&
            a_std.op == qn::PolicyOp::kResetStandard && a_ext_ts.op == qn::PolicyOp::kResetStandard &&
            a_ext_fp.op == qn::PolicyOp::kSetFixed && a_qos.op == qn::PolicyOp::kSetQos && a_qos.value == 6 &&
            a_bg1.op == qn::PolicyOp::kSetBackground && a_bg1.value == 1 && a_bg0.value == 0 &&
            qn::decode_thread_policy_set(qn::kPolicyTimeConstraint, 3, tc_ok).kr == qn::kKernInvalidArgument &&
            qn::decode_thread_policy_set(qn::kPolicyTimeConstraint, 4, tc_bad).kr == qn::kKernInvalidArgument &&
            qn::decode_thread_policy_set(qn::kPolicyTimeConstraintWithPriority, 4, tc_pri).kr == qn::kKernInvalidArgument &&
            qn::decode_thread_policy_set(qn::kPolicyQos, 1, qos_ui).kr == qn::kKernInvalidArgument &&
            qn::decode_thread_policy_set(qn::kPolicyQos, 2, qos_bad).kr == qn::kKernInvalidArgument &&
            qn::decode_thread_policy_set(qn::kPolicyQos, 2, qos_oob).kr == qn::kKernInvalidArgument &&
            qn::decode_thread_policy_set(qn::kPolicyQos, 2, qos_zero).kr == 0 &&
            qn::decode_thread_policy_set(99, 1, ext_ts).op == qn::PolicyOp::kNoop,
        "thread_policy_set decodes RT/standard/extended/QoS/BG and validates counts/bounds");

  const uint32_t rt0 = qn::apply_policy_state(0, a_rt);
  const uint32_t ui_rt = qn::apply_policy_state(qn::apply_policy_state(0, a_qos), a_rt);
  const uint32_t ui_bg = qn::apply_policy_state(qn::apply_policy_state(0, a_qos), a_bg1);
  check(qn::effective_nice_delta(rt0) == -6 && qn::effective_nice_delta(qn::apply_policy_state(rt0, a_std)) == 0 &&
            qn::effective_nice_delta(ui_rt) == -6 &&
            qn::effective_nice_delta(qn::apply_policy_state(ui_rt, a_ext_ts)) == -4 &&
            qn::effective_nice_delta(qn::apply_policy_state(ui_rt, a_ext_fp)) == 0 &&
            qn::effective_nice_delta(ui_bg) == 6 && qn::effective_nice_delta(qn::apply_policy_state(ui_bg, a_bg0)) == -4 &&
            qn::effective_nice_delta(qn::pack_state(qn::kQosDefault, false, false)) == 0 &&
            qn::effective_nice_delta(qn::pack_state(qn::kQosUtility, false, false)) == 2,
        "state transitions cover RT/STANDARD/EXTENDED/DARWIN_BG restore and workqueue reuse");

  // 5. Target nice clamping across non-negative and negative base_nice (-2, -4, -8, -10) and RLIMIT_NICE.
  check(qn::target_nice(0, -20, qn::kNiceRealtime) == -6 &&
            qn::target_nice(0, -20, qn::kNiceUserInteractive) == -4 &&
            qn::target_nice(0, -20, qn::kNiceUserInitiated) == -2 &&
            qn::target_nice(0, -20, qn::kNiceDefault) == 0 &&
            qn::target_nice(0, -20, qn::kNiceUtility) == 2 &&
            qn::target_nice(0, -20, qn::kNiceBackground) == 6 &&
            qn::target_nice(0, -3, qn::kNiceRealtime) == -3 &&
            qn::target_nice(0, -3, qn::kNiceUserInitiated) == -2 &&
            qn::target_nice(-2, -20, qn::kNiceRealtime) == qn::kGuestNiceFloor &&
            qn::target_nice(-2, -20, qn::kNiceUserInteractive) == -6 &&
            qn::target_nice(-2, -20, qn::kNiceUserInitiated) == -4 &&
            qn::target_nice(-2, -20, qn::kNiceDefault) == -2 &&
            qn::target_nice(-2, -20, qn::kNiceUtility) == 0 &&
            qn::target_nice(-2, -20, qn::kNiceBackground) == 4 &&
            qn::target_nice(-4, -20, qn::kNiceRealtime) == qn::kGuestNiceFloor &&
            qn::target_nice(-4, -20, qn::kNiceUserInteractive) == qn::kGuestNiceFloor &&
            qn::target_nice(-4, -20, qn::kNiceUserInitiated) == -6 &&
            qn::target_nice(-4, -20, qn::kNiceDefault) == -4 &&
            qn::target_nice(-4, -20, qn::kNiceUtility) == -2 &&
            qn::target_nice(-4, -20, qn::kNiceBackground) == 2 &&
            qn::target_nice(-4, -5, qn::kNiceRealtime) == -5 &&
            qn::target_nice(-8, -20, qn::kNiceRealtime) == -8 &&
            qn::target_nice(-8, -20, qn::kNiceUserInteractive) == -8 &&
            qn::target_nice(-8, -20, qn::kNiceUserInitiated) == -8 &&
            qn::target_nice(-8, -20, qn::kNiceDefault) == -8 &&
            qn::target_nice(-8, -20, qn::kNiceUtility) == -6 &&
            qn::target_nice(-8, -20, qn::kNiceBackground) == -2 &&
            qn::target_nice(-10, -20, qn::kNiceRealtime) == -10 &&
            qn::target_nice(-10, -20, qn::kNiceDefault) == -10 &&
            qn::target_nice(-10, -20, qn::kNiceUtility) == -8 &&
            qn::target_nice(-10, -20, qn::kNiceBackground) == -4 &&
            qn::target_nice(16, -20, qn::kNiceBackground) == 19 &&
            qn::target_nice(16, -20, qn::kNiceRealtime) == 10,
        "target_nice keeps guest boosts at/above -7 (or base_nice when <= -7) and preserves demotions");

  // 6. Workqueue/workloop request QoS keeps base QoS for guest upcall while scheduling at override QoS.
  const auto wq_up = qn::decode_workq_request_qos(make_pp(qn::kQosUtility, 0, qn::kPrioOvercommitFlag, qn::kQosUserInteractive));
  const auto wq_lo = qn::decode_workq_request_qos(make_pp(qn::kQosUserInitiated, 0, 0, qn::kQosBackground));
  const auto wq_def_ovr = qn::decode_workq_request_qos(make_pp(0, 0, 0, qn::kQosUserInteractive));
  const auto wq_def = qn::decode_workq_request_qos(0);
  const auto wq_bg = qn::decode_workq_request_qos(make_pp(qn::kQosBackground, 0));
  const auto wq_sched = qn::decode_workq_request_qos(qn::kPrioSchedPriFlag | make_pp(qn::kQosUtility, 0, 0, qn::kQosUserInteractive));
  check(wq_up.upcall_qos == qn::kQosUtility && wq_up.sched_qos == qn::kQosUserInteractive &&
            qn::nice_for_qos(wq_up.upcall_qos) == qn::kNiceUtility &&
            qn::nice_for_qos(wq_up.sched_qos) == qn::kNiceUserInteractive &&
            wq_lo.upcall_qos == qn::kQosUserInitiated && wq_lo.sched_qos == qn::kQosUserInitiated &&
            wq_def_ovr.upcall_qos == qn::kQosDefault && wq_def_ovr.sched_qos == qn::kQosUserInteractive &&
            wq_def.upcall_qos == qn::kQosDefault && wq_def.sched_qos == qn::kQosDefault &&
            wq_bg.upcall_qos == qn::kQosBackground && wq_bg.sched_qos == qn::kQosBackground &&
            wq_sched.upcall_qos == qn::kQosDefault && wq_sched.sched_qos == qn::kQosDefault,
        "decode_workq_request_qos keeps base QoS for upcall queue selection and uses override for host nice");

  printf("qosnicetest: %s\n", failures ? "FAIL" : "PASS");
  return failures ? 1 : 0;
}
