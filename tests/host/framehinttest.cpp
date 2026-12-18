// SPDX-License-Identifier: GPL-3.0-or-later

// Host test of the frame hint's timing, thread selection and fallback on service refusal.
//   scripts/test-host.sh
#include <pthread.h>

#include <algorithm>
#include <cstdarg>
#include <cstdio>
#include <string>
#include <unordered_map>
#include <vector>

#include "../../gpu/host/frame_hint.hpp"

static int failures;

static void check(bool ok, const char* what) {
  printf("%s %s\n", ok ? "ok" : "FAIL", what);
  if (!ok) ++failures;
}

namespace {

// What the test's hint service is: its cap, the sessions it takes, and this process's threads.
struct Fake {
  std::vector<int32_t> threads;
  std::vector<int32_t> workers;  // the library's background threads among them
  std::vector<int32_t> window;   // the library's window thread among them
  std::vector<int32_t> frame;    // the core translation/display threads among them
  std::vector<int32_t> vgpu;     // the frame-critical vGPU control/queue/lane/surface threads
  int32_t self = 0;
  int64_t now = 0;
  int cap = 0;                                        // 0: no advertised limit
  int64_t rate = 16666666;                            // the preferred update rate (-1: no HAL)
  size_t refuse_above = static_cast<size_t>(-1);      // sessions over more threads are refused
  int32_t refuse_tid = 0;                             // if present in tids, refuse create/setThreads
  bool drop_refused_tid_on_next_scan = false;         // remove refuse_tid after first refusal
  int creates = 0, sets = 0, closes = 0, scans = 0;
  std::vector<int64_t> targets, reports;
  struct WorkloadIncrease {
    bool cpu;
    bool gpu;
    std::string name;
  };
  std::vector<WorkloadIncrease> workload_increases;
  std::vector<size_t> asked;                        // each session's threads, as asked for
  std::vector<std::vector<int32_t>> made;           // each create attempt
  std::vector<std::vector<int32_t>> set_to;         // each setThreads'
  std::vector<std::string> log;
};

Fake* g;

std::vector<int32_t> seam_threads() { ++g->scans; return g->threads; }
int64_t seam_now() { return g->now; }
int32_t seam_self() { return g->self; }
FrameHint::ThreadKind seam_thread_kind(int32_t tid) {
  for (int32_t window : g->window)
    if (window == tid) return FrameHint::ThreadKind::kWindow;
  for (int32_t frame : g->frame)
    if (frame == tid) return FrameHint::ThreadKind::kFrame;
  for (int32_t vgpu : g->vgpu)
    if (vgpu == tid) return FrameHint::ThreadKind::kVgpu;
  for (int32_t worker : g->workers)
    if (worker == tid) return FrameHint::ThreadKind::kLibrary;
  return FrameHint::ThreadKind::kHost;
}
bool has_refused_tid(const int32_t* tids, size_t size) {
  if (!g->refuse_tid) return false;
  for (size_t i = 0; i < size; ++i)
    if (tids[i] == g->refuse_tid) return true;
  return false;
}
void* seam_create(void*, const int32_t* tids, size_t size, int64_t) {
  ++g->creates;
  g->asked.push_back(size);
  g->made.emplace_back(tids, tids + size);
  if (has_refused_tid(tids, size)) {
    if (g->drop_refused_tid_on_next_scan) {
      g->threads.erase(std::remove(g->threads.begin(), g->threads.end(), g->refuse_tid),
                       g->threads.end());
      g->drop_refused_tid_on_next_scan = false;
    }
    return nullptr;
  }
  return size > g->refuse_above ? nullptr : static_cast<void*>(g);
}
int seam_update_target(void*, int64_t target) { g->targets.push_back(target); return 0; }
int seam_report(void*, int64_t actual) { g->reports.push_back(actual); return 0; }
void seam_close(void*) { ++g->closes; }
int seam_set_threads(void*, const pid_t* tids, size_t size) {
  ++g->sets;
  g->set_to.emplace_back(tids, tids + size);
  if (has_refused_tid(tids, size)) {
    if (g->drop_refused_tid_on_next_scan) {
      g->threads.erase(std::remove(g->threads.begin(), g->threads.end(), g->refuse_tid),
                       g->threads.end());
      g->drop_refused_tid_on_next_scan = false;
    }
    return -1;
  }
  return size > g->refuse_above ? -1 : 0;
}
int seam_max_threads(void*) { return g->cap; }
int seam_notify_workload_increase(void*, bool cpu, bool gpu, const char* name) {
  g->workload_increases.push_back({cpu, gpu, name ? name : ""});
  return 0;
}
int64_t seam_preferred_rate(void*) { return g->rate; }

void seam_say(const char* fmt, ...) {
  char line[512];
  va_list ap;
  va_start(ap, fmt);
  vsnprintf(line, sizeof line, fmt, ap);
  va_end(ap);
  g->log.push_back(line);
}

FrameHint::Seams test_seams() {
  FrameHint::Seams seams;
  seams.threads = seam_threads;
  seams.now = seam_now;
  seams.self = seam_self;
  seams.thread_kind = seam_thread_kind;
  seams.create = seam_create;
  seams.update_target = seam_update_target;
  seams.report = seam_report;
  seams.close = seam_close;
  seams.set_threads = seam_set_threads;
  seams.max_threads = seam_max_threads;
  seams.notify_workload_increase = seam_notify_workload_increase;
  seams.preferred_rate = seam_preferred_rate;
  return seams;
}

size_t logged(const char* text) {
  size_t n = 0;
  for (const std::string& line : g->log)
    if (line.find(text) != std::string::npos) ++n;
  return n;
}

// A second of a frame stream: a 5 ms frame against 120 Hz's target.
void second(FrameHint& hint) {
  g->now += 1000000000;
  hint.report(5000000, 8333333);
}

void test_frame_policy() {
  Fake fake;
  g = &fake;
  fake.threads = {101, 102, 103};
  fake.cap = 1;
  FrameHint hint(seam_say, test_seams(), &fake);
  hint.report(5000000, 8000000);
  check(fake.asked == std::vector<size_t>({3}), "ordinary session takes all threads despite a smaller graphics cap");
  fake.now = 250000000;
  hint.report(4000000, 8000000);
  fake.now += 250000001;
  hint.report(3000000, 8000000);
  fake.now += 10000000;
  hint.report(3000000, 16000000);
  check(fake.targets == std::vector<int64_t>({6000000, 12000000}), "target follows 75% of the frame period");
  check(fake.reports == std::vector<int64_t>({5000000, 4000000, 12000000, 3000000}),
        "only the first frame after more than 250 ms idle gets a boost");
  fake.now = 1999999999;
  hint.report(5000000, 16000000);
  check(fake.scans == 1 && logged("longest 5.0") == 1, "scan immediately and log measured frame times");
  fake.now++;
  hint.report(5000000, 16000000);
  check(fake.scans == 2 && fake.sets == 0, "refresh at two seconds with no change to the session");
}

void test_cap_after_refusal() {
  Fake fake;
  g = &fake;
  fake.self = 130;
  fake.cap = 5;
  fake.refuse_above = 5;
  for (int32_t tid = 101; tid <= 146; ++tid) fake.threads.push_back(tid);
  FrameHint hint(seam_say, test_seams(), &fake);
  second(hint);
  check(fake.asked == std::vector<size_t>({32, 5}),
        "try the advertised five after 32 of the 46 were refused");
  check(fake.made.size() == 2 && fake.made[1].size() == 5 && fake.made[1][0] == 130,
        "and takes the thread reporting the frame first");
  check(logged("refused") == 0, "no final refusal");
}

void test_thread_cap() {
  Fake fake;
  g = &fake;
  fake.self = 130;
  for (int32_t tid = 101; tid <= 145; ++tid) fake.threads.push_back(tid);  // 45 threads, none refused
  FrameHint hint(seam_say, test_seams(), &fake);
  second(hint);
  check(fake.asked == std::vector<size_t>({32}), "never more than 32 ids are handed over");
  check(fake.made[0].size() == 32 && fake.made[0][0] == 130 && fake.made[0].back() == 132,
        "over the cap, the preferred threads truncated: the reporter's first, then the host's in order");
  check(logged("takes 32 of the 45 threads") == 1, "one line for the truncated session");
  for (int32_t tid = 146; tid <= 150; ++tid) fake.threads.push_back(tid);
  second(hint);
  second(hint);
  check(fake.sets == 0, "new background workers outside the cap do not renew the session");
  fake.window.push_back(150);
  fake.threads.push_back(151);
  second(hint);
  second(hint);
  check(fake.sets == 1 && fake.set_to[0].size() == 32 && fake.set_to[0][1] == 150,
        "a new window thread enters the capped session");
}

void test_placement_snapshot() {
  Fake fake;
  g = &fake;
  fake.self = 10;
  fake.threads = {10, 11};
  FrameHint hint(seam_say, test_seams(), &fake);
  auto frame = [&] { hint.report(4000000, 8000000, true, true); };
  frame();
  fake.now += 1000000000;
  hint.offer_threads({{12, "worker"}, {10, "reporter"}});
  fake.now += 1100000000;
  frame();
  check(fake.scans == 1 && fake.sets == 0 && fake.reports.size() == 2,
        "resume reports immediately without a stale snapshot or a second scan");
  std::vector<FrameHint::Thread> workers;
  for (int tid = 50; tid >= 10; --tid)
    workers.push_back({tid, tid == 49 ? "reims-vgpu.wind" : "host"});
  hint.offer_threads(workers);
  frame();
  check(fake.scans == 1 && fake.sets == 1 && fake.set_to[0].size() == 32 &&
        fake.set_to[0][0] == 10 && fake.set_to[0][1] == 49 && fake.set_to[0][2] == 11,
        "a placement snapshot supplies the names and sorted IDs while keeping the reporter first");
  hint.offer_threads({{10, "reporter"}});
  frame();
  check(fake.sets == 1, "a new scan does not shorten the two second refresh interval");
  fake.now += 2000000000;
  hint.offer_threads({{10, "reporter"}, {70, "rvg-compile-1"}});
  frame();
  check(fake.scans == 1 && fake.sets == 2 && fake.set_to.back() == std::vector<int32_t>{10},
        "a fresh snapshot retires workers without re-reading proc");
}

void test_refused_then_smaller() {
  Fake fake;
  g = &fake;
  fake.refuse_above = 5;
  for (int32_t tid = 101; tid <= 110; ++tid) fake.threads.push_back(tid);
  auto seams = test_seams();
  seams.max_threads = nullptr;
  FrameHint hint(seam_say, seams, &fake);
  second(hint);
  check(fake.asked == std::vector<size_t>({10, 5}), "10 threads were refused and 5 taken");
  check(fake.made.size() == 2 && fake.made[1] == std::vector<int32_t>({101, 102, 103, 104, 105}),
        "the session's 5 are the first of the set");
  check(logged("was refused") == 0, "a refusal that was recovered from is not a line of its own");
  check(logged("takes 5 of the 10 threads") == 1, "one line for the session that was taken");
}

void test_no_retry_while_threads_stand() {
  Fake fake;
  g = &fake;
  fake.refuse_above = 5;
  for (int32_t tid = 101; tid <= 110; ++tid) fake.threads.push_back(tid);
  FrameHint hint(seam_say, test_seams(), &fake);
  second(hint);
  const int creates = fake.creates;
  for (int i = 0; i < 20; ++i) second(hint);
  check(fake.creates == creates && fake.sets == 0, "the session is not asked for again");
  check(logged("takes 5 of the 10 threads") == 1, "and no line is written again");
}

void test_all_refused_is_not_retried() {
  Fake fake;
  g = &fake;
  fake.refuse_above = 0;
  for (int32_t tid = 101; tid <= 110; ++tid) fake.threads.push_back(tid);
  FrameHint hint(seam_say, test_seams(), &fake);
  second(hint);
  check(fake.asked == std::vector<size_t>({10, 5, 3, 2, 1}), "down to one thread, then nothing");
  for (int i = 0; i < 20; ++i) second(hint);
  check(fake.creates == 5, "no session is asked for again while the threads stand");
  check(logged("was refused") == 1, "one refusal line");
  fake.threads.push_back(111);
  second(hint);
  check(fake.scans == 12 && fake.creates == 5, "a refusal also respects the two-second scan interval");
  second(hint);
  check(fake.creates == 10 && fake.asked.size() == 10 && fake.asked[5] == 11,
        "a changed set asks once more, from its size down");
  check(logged("was refused") == 1, "still one refusal line");
}

// A Galaxy S21 Ultra's service: no HAL, every session refused.
void test_no_hal_is_not_retried() {
  Fake fake;
  g = &fake;
  fake.rate = -1;
  fake.refuse_above = 0;
  for (int32_t tid = 101; tid <= 140; ++tid) fake.threads.push_back(tid);
  FrameHint hint(seam_say, test_seams(), &fake);
  second(hint);
  check(fake.asked == std::vector<size_t>({32, 16, 8, 4, 2, 1}), "without a HAL, down to one thread once");
  check(logged("has no hint sessions") == 1 && logged("was refused") == 0, "one line naming the HAL");
  fake.threads.push_back(141);
  for (int i = 0; i < 10; ++i) second(hint);
  check(fake.creates == 6 && fake.scans == 2 && fake.reports.empty(),
        "and nothing more: no scan, no session, no report, even when the threads change");
}

// A negative rate alone does not stop a service that takes the session.
void test_no_rate_but_session_taken() {
  Fake fake;
  g = &fake;
  fake.rate = -1;
  fake.refuse_above = 5;
  for (int32_t tid = 101; tid <= 110; ++tid) fake.threads.push_back(tid);
  auto seams = test_seams();
  seams.max_threads = nullptr;
  FrameHint hint(seam_say, seams, &fake);
  second(hint);
  check(fake.asked == std::vector<size_t>({10, 5}) && fake.reports.size() == 1,
        "a negative rate still halves a refusal, and the smaller session is used");
  check(logged("has no hint sessions") == 0, "with no line naming the HAL");
  Fake taken;
  g = &taken;
  taken.rate = -1;
  for (int32_t tid = 101; tid <= 103; ++tid) taken.threads.push_back(tid);
  FrameHint other(seam_say, test_seams(), &taken);
  second(other);
  check(taken.creates == 1 && taken.reports.size() == 1 && logged("has no hint sessions") == 0,
        "a session taken despite a negative rate is used as usual");
}

void test_growth_after_a_session() {
  Fake fake;
  g = &fake;
  fake.cap = 5;
  fake.refuse_above = 5;
  fake.workers = {201, 202, 203, 301};
  fake.threads = {101, 102, 103, 201, 202, 203, 301};
  FrameHint hint(seam_say, test_seams(), &fake);
  second(hint);
  check(fake.made.size() == 1 && fake.made[0] == std::vector<int32_t>({101, 102, 103}),
        "library workers are excluded even when total threads are under the cap");
  fake.threads = {101, 102, 103, 104, 105, 106, 201, 202, 203, 301};
  second(hint);
  second(hint);
  check(fake.creates == 1 && fake.closes == 0, "the session is changed in place");
  check(fake.sets == 2 && fake.set_to[0] == std::vector<int32_t>({101, 102, 103, 104, 105, 106}) &&
            fake.set_to[1] == std::vector<int32_t>({101, 102, 103, 104, 105}),
        "and grows in place with non-library threads while respecting the cap");
  fake.refuse_above = 10;
  fake.threads.push_back(107);
  second(hint);
  second(hint);
  check(fake.sets == 3 &&
            fake.set_to.back() == std::vector<int32_t>({101, 102, 103, 104, 105, 106, 107}),
        "a changed set can grow past the old fallback without adding workers");
}

void test_recreate_without_set_threads() {
  Fake fake;
  g = &fake;
  fake.threads = {101, 102, 103, 104, 105, 106};
  fake.cap = 4;
  fake.refuse_above = 2;
  auto seams = test_seams();
  seams.set_threads = nullptr;
  FrameHint hint(seam_say, seams, &fake);
  second(hint);
  check(fake.asked == std::vector<size_t>({6, 4, 2}), "keep shrinking if the advertised count also fails");
  fake.threads.push_back(107);
  fake.refuse_above = 7;
  second(hint);
  second(hint);
  check(fake.closes == 1 && fake.sets == 0 && fake.made.back() == fake.threads,
        "without setThreads, recreate with the new full set");
}

void test_frame_threads_prioritized() {
  Fake fake;
  g = &fake;
  fake.self = 950;
  fake.cap = 5;
  fake.refuse_above = 5;
  fake.workers = {901, 902, 903, 904};  // the library's background (compile) threads
  fake.window = {915};                  // reims-vgpu.wind, last in TID order
  fake.frame = {911, 912, 913, 914};    // m2v-submit, m2v-complete, gpu-service, display-link
  fake.vgpu = {50, 51, 52};             // early-TID rvg-control, rvg-queue-, rvg-lane- threads
  fake.threads = {50, 51, 52, 950, 901, 911, 101, 902, 912, 102, 903, 913, 103, 904, 914, 104, 105, 915, 106};
  FrameHint hint(seam_say, test_seams(), &fake);
  second(hint);
  check(fake.asked == std::vector<size_t>({15, 5}),
        "a capped hint session excludes kLibrary workers first and falls back to five threads");
  check(fake.made.size() == 2 &&
            fake.made[1] == std::vector<int32_t>({950, 915, 911, 912, 913}),
        "the window thread is taken ahead of core frame threads, and early vGPU threads do not displace kFrame");
}

void test_vgpu_threads_above_host_and_workers() {
  Fake fake;
  g = &fake;
  fake.self = 950;
  fake.cap = 6;
  fake.refuse_above = 6;
  fake.workers = {901, 902};
  fake.window = {915};
  fake.frame = {911, 912};
  fake.vgpu = {801, 802, 803};
  fake.threads = {101, 102, 801, 802, 803, 901, 902, 911, 912, 915, 950};
  FrameHint hint(seam_say, test_seams(), &fake);
  second(hint);
  check(fake.made.size() == 2 &&
            fake.made[1] == std::vector<int32_t>({950, 915, 911, 912, 801, 802}),
        "kVgpu threads sit below kFrame and ahead of host and background library threads");
}

void test_sparse_resume() {
  Fake fake;
  g = &fake;
  fake.threads = {101, 102};
  FrameHint hint(seam_say, test_seams(), &fake);
  auto frame = [&](int gap_ms, int work_ms = 3) {
    fake.now += gap_ms * 1000000LL;
    hint.report(work_ms * 1000000LL, 8000000);
  };
  frame(0);
  for (int gap : {82, 115, 99, 99, 82}) frame(gap);
  check(fake.workload_increases.empty() && fake.reports.back() == 3000000,
        "idle Home Screen updates keep their measured duration");
  frame(33);
  check(fake.workload_increases.size() == 1 && fake.reports.back() == 12000000,
        "the first animation frame after sparse updates gets the resume hint");
  frame(16);
  frame(8);
  check(fake.workload_increases.size() == 1 && fake.reports.back() == 3000000,
        "ongoing animation does not repeat the hint");
  for (int i = 0; i < 4; ++i) frame(90, 80);
  frame(16);
  check(fake.workload_increases.size() == 1, "expensive frames do not count as idle time");
  frame(100);
  frame(100);
  frame(16);
  check(fake.workload_increases.size() == 1, "a short slowdown does not count as idle");
  for (int i = 0; i < 4; ++i) frame(100);
  frame(300);
  frame(16);
  check(fake.workload_increases.size() == 2, "a full idle gap consumes the sparse run");
}

void test_workload_increase_on_idle_resume() {
  Fake fake;
  g = &fake;
  fake.threads = {101, 102};
  FrameHint hint(seam_say, test_seams(), &fake);
  hint.report(4000000, 8000000);
  fake.now += 250000000;
  hint.report(4000000, 8000000);
  check(fake.workload_increases.empty(), "no workload increase notification at or under idle gap threshold");
  fake.now += 250000001;
  hint.report(3000000, 8000000);
  check(fake.workload_increases.size() == 1 && fake.workload_increases[0].cpu &&
            fake.workload_increases[0].gpu,
        "idle resume notifies CPU and GPU workload increase");
  fake.now += 10000000;
  hint.report(3000000, 8000000);
  check(fake.workload_increases.size() == 1, "active follow-up frames do not repeat workload increase");

  Fake legacy;
  g = &legacy;
  legacy.threads = {101, 102};
  auto seams = test_seams();
  seams.notify_workload_increase = nullptr;
  FrameHint legacy_hint(seam_say, seams, &legacy);
  legacy_hint.report(4000000, 8000000);
  legacy.now += 250000001;
  legacy_hint.report(3000000, 8000000);
  check(legacy.reports == std::vector<int64_t>({4000000, 12000000}),
        "without API 36 workload increase, idle resume still keeps boosted duration fallback");
}

// Exercise the real /proc name reader. An ordinary host thread precedes the
// decoder helper in the list, but only one slot is left after the reporting thread.
void test_decoder_name() {
  Fake fake;
  g = &fake;
  const auto decoder = static_cast<int32_t>(syscall(SYS_gettid));
  fake.self = 10000001;
  fake.threads = {fake.self, 10000002, decoder};
  fake.refuse_above = 2;
  auto seams = test_seams();
  seams.thread_kind = nullptr;
  FrameHint hint(seam_say, seams, &fake);
  char saved[16] = {};
  pthread_getname_np(pthread_self(), saved, sizeof saved);
  pthread_setname_np(pthread_self(), "rvg-helper");
  second(hint);
  pthread_setname_np(pthread_self(), saved);
  check(fake.made.size() == 2 && fake.made.back() == std::vector<int32_t>({fake.self, decoder}),
        "a command buffer decoder helper precedes ordinary host threads");
}

void test_timeout_samples() {
  Fake fake;
  g = &fake;
  fake.threads = {101, 102};
  fake.now = 5000000000;
  FrameHint hint(seam_say, test_seams(), &fake);
  hint.report(5000000, 8000000);
  fake.now += 50000000;
  hint.report(50000000, 8000000, false);
  check(fake.reports == std::vector<int64_t>({5000000, 50000000}),
        "a timed-out present still reports its elapsed time to the hint service");
  fake.now += 950000000;
  hint.report(6000000, 8000000);
  check(logged("2 frames in") == 1 && logged("longest 6.0") == 1 && logged("longest 50.0") == 0,
        "only confirmed draws enter swap-to-picture median and longest times");
  check(logged("1 presents timed out") == 1,
        "timed-out presents are counted separately");

  Fake only_timeouts;
  g = &only_timeouts;
  only_timeouts.threads = {101};
  only_timeouts.now = 1000000000;
  FrameHint timeout_hint(seam_say, test_seams(), &only_timeouts);
  timeout_hint.report(50000000, 8000000, false);
  only_timeouts.now += 1000000000;
  timeout_hint.report(50000000, 8000000, false);
  check(only_timeouts.reports.size() == 2 && logged("0 frames drawn") == 1 &&
            logged("2 presents timed out") == 1,
        "a second of only timeouts logs them without a swap-to-picture sample");
}

void test_library_threads_excluded_at_all_counts() {
  // <= 32 total threads: kLibrary workers never enter the session, and worker churn does not call setThreads.
  {
    Fake fake;
    g = &fake;
    fake.window = {101};
    fake.frame = {102, 103};
    fake.vgpu = {104};
    fake.workers = {201, 202, 203, 204};
    fake.threads = {101, 102, 103, 104, 201, 202, 203};
    FrameHint hint(seam_say, test_seams(), &fake);
    second(hint);
    check(fake.made.size() == 1 && fake.made[0] == std::vector<int32_t>({101, 102, 103, 104}),
          "kLibrary workers are excluded when total threads <= 32");
    fake.threads.push_back(204);
    second(hint);
    second(hint);
    check(fake.sets == 0, "spawning a kLibrary worker does not churn the ADPF session");
  }
  // > 32 total threads: kLibrary workers are excluded and 32-thread ceiling is preserved.
  {
    Fake fake;
    g = &fake;
    fake.self = 500;
    for (int32_t tid = 101; tid <= 135; ++tid) fake.threads.push_back(tid);
    for (int32_t tid = 201; tid <= 208; ++tid) {
      fake.workers.push_back(tid);
      fake.threads.push_back(tid);
    }
    fake.threads.push_back(500);
    FrameHint hint(seam_say, test_seams(), &fake);
    second(hint);
    bool has_worker = false;
    if (!fake.made.empty()) {
      for (int32_t tid : fake.made[0])
        if (tid >= 201 && tid <= 208) has_worker = true;
    }
    check(fake.made.size() == 1 && fake.made[0].size() == 32 && !has_worker,
          "over 32 threads, session preserves the 32-thread cap and excludes all kLibrary workers");
  }
}

void test_live_tid_retry_on_transient_exit() {
  // On create: a transient exited TID causes EINVAL, live refresh drops it and succeeds without shrinking.
  {
    Fake fake;
    g = &fake;
    fake.cap = 5;
    fake.refuse_tid = 999;
    fake.drop_refused_tid_on_next_scan = true;
    fake.threads = {101, 102, 103, 104, 105, 106, 107, 108, 109, 999};
    FrameHint hint(seam_say, test_seams(), &fake);
    second(hint);
    check(fake.asked == std::vector<size_t>({10, 9}),
          "transient exited TID triggers one live-TID refresh and retries without shrinking");
    check(fake.made.size() == 2 &&
              fake.made[1] == std::vector<int32_t>({101, 102, 103, 104, 105, 106, 107, 108, 109}),
          "retried session keeps all nine live threads");
    check(logged("was refused") == 0, "recovered transient-TID refusal is not logged as a refusal");
  }
  // On setThreads: same recovery without shrinking an existing session.
  {
    Fake fake;
    g = &fake;
    fake.cap = 5;
    fake.threads = {101, 102, 103, 104, 105, 106};
    FrameHint hint(seam_say, test_seams(), &fake);
    second(hint);
    fake.refuse_tid = 888;
    fake.drop_refused_tid_on_next_scan = true;
    fake.threads = {101, 102, 103, 104, 105, 106, 107, 888};
    second(hint);
    second(hint);
    check(fake.sets == 2 &&
              fake.set_to.back() == std::vector<int32_t>({101, 102, 103, 104, 105, 106, 107}),
          "setThreads failure from a transient exited TID recovers via live-TID retry without shrinking");
  }
}

void test_concurrent_rename_during_adpf_selection() {
  static int calls = 0;
  calls = 0;
  Fake fake;
  g = &fake;
  // 33 threads initially qualify (> kMaxSessionThreads = 32), triggering preferred() ranking.
  // If thread_kind were called twice, threads 1001..1005 would flip to kLibrary on the second pass
  // and shrink ranked below 32. Single-pass classification keeps 32 valid entries.
  for (int i = 0; i < 33; ++i) fake.threads.push_back(1000 + i);
  auto seams = test_seams();
  seams.thread_kind = [](int32_t tid) {
    ++calls;
    if (calls > 33 && tid >= 1001 && tid <= 1005) return FrameHint::ThreadKind::kLibrary;
    return FrameHint::ThreadKind::kHost;
  };
  FrameHint hint(seam_say, seams, &fake);
  second(hint);
  check(calls == 33, "thread_kind is queried once per thread per scan");
  check(fake.asked.size() == 1 && fake.asked[0] == 32 && fake.made[0].size() == 32,
        "ADPF session count matches ranked threads with no out-of-bounds read");
}

void test_driver_and_display_reader_classification() {
  for (const char* comm :
       {"mali-event-hand", "mali-event-hand\n", "ImageReader-117", "ImageReader-117\n"}) {
    check(FrameHint::classify_comm(comm) == FrameHint::ThreadKind::kVgpu, comm);
  }
  for (const char* comm : {"rvg-event-waits", "rvg-event-waits\n", "rvg-compile-0"}) {
    check(FrameHint::classify_comm(comm) == FrameHint::ThreadKind::kLibrary, comm);
  }
  for (const char* comm :
       {"ImageReader", "mali-event", "mali-utility-wo", "mali-mem-purge", "mali-cmar-backe"}) {
    check(FrameHint::classify_comm(comm) == FrameHint::ThreadKind::kHost, comm);
  }

  // On capped devices (e.g. OnePlus CPH2651), ImageReader-* and mali-event-hand spawn before
  // m2v-submit, m2v-complete, gpu-service, and display-link. Keeping them in kVgpu prevents early
  // TIDs from evicting any of the four kFrame threads while still ranking them ahead of kHost when
  // slots allow, and rvg-event-waits stays excluded in kLibrary.
  static const std::vector<FrameHint::Thread>* comm_table = nullptr;
  const std::vector<FrameHint::Thread> entries = {
      {101, "gpu-host"},
      {102, "Binder:gpu_1"},
      {110, "ImageReader-117"},
      {115, "mali-event-hand"},
      {120, "rvg-event-waits"},
      {125, "rvg-compile-0"},
      {500, "m2v-submit"},
      {501, "m2v-complete"},
      {502, "gpu-service"},
      {503, "display-link"},
      {600, "reims-vgpu.wind"},
      {950, "reporter"},
  };
  comm_table = &entries;
  auto comm_seams = [] {
    auto seams = test_seams();
    seams.thread_kind = [](int32_t tid) {
      for (const FrameHint::Thread& entry : *comm_table)
        if (entry.tid == tid) return FrameHint::classify_comm(entry.comm.c_str());
      return FrameHint::ThreadKind::kHost;
    };
    return seams;
  };

  {
    Fake fake;
    g = &fake;
    fake.self = 950;
    fake.cap = 5;
    fake.refuse_above = 5;
    for (const FrameHint::Thread& entry : entries) fake.threads.push_back(entry.tid);
    FrameHint hint(seam_say, comm_seams(), &fake);
    second(hint);
    check(fake.asked == std::vector<size_t>({10, 5}),
          "5-cap session excludes rvg-event-waits and rvg-compile-0 first and falls back to five");
    check(fake.made.size() == 2 &&
              fake.made[1] == std::vector<int32_t>({950, 600, 500, 501, 502}),
          "under cap 5, early-TID ImageReader-117 and mali-event-hand stay behind m2v-submit, m2v-complete, and gpu-service");
  }

  {
    Fake fake;
    g = &fake;
    fake.self = 950;
    fake.cap = 6;
    fake.refuse_above = 6;
    for (const FrameHint::Thread& entry : entries) fake.threads.push_back(entry.tid);
    FrameHint hint(seam_say, comm_seams(), &fake);
    second(hint);
    check(fake.asked == std::vector<size_t>({10, 6}),
          "6-cap session excludes kLibrary threads first and falls back to six");
    check(fake.made.size() == 2 &&
              fake.made[1] == std::vector<int32_t>({950, 600, 500, 501, 502, 503}),
          "under cap 6, all four kFrame threads (m2v-submit, m2v-complete, gpu-service, display-link) stay ahead of ImageReader-117 and mali-event-hand");
  }

  {
    Fake fake;
    g = &fake;
    fake.self = 950;
    fake.cap = 8;
    fake.refuse_above = 8;
    for (const FrameHint::Thread& entry : entries) fake.threads.push_back(entry.tid);
    FrameHint hint(seam_say, comm_seams(), &fake);
    second(hint);
    check(fake.made.size() == 2 &&
              fake.made[1] == std::vector<int32_t>({950, 600, 500, 501, 502, 503, 110, 115}),
          "with slots past kFrame, ImageReader-117 and mali-event-hand outrank earlier kHost threads while rvg-event-waits remains excluded");
  }

  // Under the 32-thread cap with 30 sleeping rvg-queue-* daemons, ImageReader-* and
  // mali-event-hand must not lose slots to sleeping queues on initial fill or when new
  // foreground lanes arrive.
  {
    Fake fake;
    g = &fake;
    fake.self = 10;
    fake.threads = {10, 11};
    FrameHint hint(seam_say, test_seams(), &fake);
    auto has_tid = [](const std::vector<int32_t>& tids, int32_t want) {
      return std::find(tids.begin(), tids.end(), want) != tids.end();
    };
    fake.now = 1000000000;
    hint.report(5000000, 8333333, true, true);
    std::vector<FrameHint::Thread> snap = {
        {10, "display-link-rx", 4}, {11, "reims-vgpu.wind", 6}, {12, "m2v-submit", 8},
        {13, "m2v-complete", 7},    {14, "gpu-service", 5},     {15, "display-link", 3},
        {16, "rvg-control", 9},     {110, "ImageReader-117", 4}, {115, "mali-event-hand", 5},
    };
    for (int32_t tid = 200; tid < 230; ++tid)
      snap.push_back({tid, "rvg-queue-" + std::to_string(tid - 200), 10});
    fake.now += 2000000000;
    hint.offer_threads(snap);
    hint.report(5000000, 8333333, true, true);
    check(fake.sets == 1 && fake.set_to.back().size() == 32 &&
              has_tid(fake.set_to.back(), 110) && has_tid(fake.set_to.back(), 115),
          "ImageReader-117 and mali-event-hand rank ahead of sleeping rvg-queue-* on 32-thread fill");
    snap.push_back({4201, "rvg-lane-0x1000", 0});
    snap.push_back({4202, "rvg-lane-0x2000", 0});
    fake.now += 2000000000;
    hint.offer_threads(snap);
    hint.report(5000000, 8333333, true, true);
    check(fake.sets == 2 && fake.set_to.back().size() == 32 &&
              has_tid(fake.set_to.back(), 110) && has_tid(fake.set_to.back(), 115) &&
              has_tid(fake.set_to.back(), 4201) && has_tid(fake.set_to.back(), 4202),
          "fresh foreground lanes evict sleeping rvg-queue-* before ImageReader-117 and mali-event-hand");
  }
}

void test_parse_proc_stat() {
  std::string comm;
  uint64_t ticks = 0;
  check(FrameHint::parse_proc_stat(
            "4201 (rvg-lane-0x1000) S 100 100 100 0 -1 4194560 12 0 0 0 18 7 0 0 20 0 60 0 100\n",
            &comm, &ticks) && comm == "rvg-lane-0x1000" && ticks == 25,
        "proc stat extracts comm and utime + stime ticks");
  check(FrameHint::parse_proc_stat(
            "4202 (rvg (lane) )x() R 100 100 100 0 -1 4194560 0 0 0 0 40 2 0 0 20 0 60 0\n",
            &comm, &ticks) && comm == "rvg (lane) )x(" && ticks == 42,
        "proc stat handles spaces and parentheses inside comm via strrchr");
  check(FrameHint::parse_proc_stat("9 (x) S 1 1 1 0 -1 0 0 0 0 0 18446744073709551612 10 0 0\n",
                                   &comm, &ticks) && ticks == UINT64_MAX,
        "proc stat saturates 64-bit utime + stime overflow");
  bool accepted_bad = false;
  for (const char* bad : {static_cast<const char*>(nullptr), "10 no-parens S 1 1 1 0 -1 0 0 0 0 0 1 2\n",
                          "10 )flipped( S 1 1 1 0 -1 0 0 0 0 0 1 2\n", "10 (nospace)S 1 1 1 0 -1 0 0 0 0 0 1 2\n",
                          "10 (short) S 1 1 1 0 -1 0 0 0 0 0 1\n", "10 (short) S 1 1 1 0 -1\r\n18 7\n",
                          "10 (neg) S 1 1 1 0 -1 0 0 0 0 0 -1 2\n", "10 (ws) S 1 1 1 0 -1 0 0 0 0 0 \v1 2\n"})
    accepted_bad |= FrameHint::parse_proc_stat(bad, &comm, &ticks);
  check(!accepted_bad, "proc stat rejects malformed lines");
  check(FrameHint::classify_vgpu_role("rvg-control") == FrameHint::VgpuRole::kControl &&
            FrameHint::classify_vgpu_role("rvg-refresh") == FrameHint::VgpuRole::kControl &&
            FrameHint::classify_vgpu_role("rvg-ring0-2") == FrameHint::VgpuRole::kControl &&
            FrameHint::classify_vgpu_role("rvg-lane-0x1000") == FrameHint::VgpuRole::kLane &&
            FrameHint::classify_vgpu_role("rvg-queue-0") == FrameHint::VgpuRole::kQueue &&
            FrameHint::classify_vgpu_role("rvg-helper") == FrameHint::VgpuRole::kOther &&
            FrameHint::classify_vgpu_role("rvg-surfaces-0") == FrameHint::VgpuRole::kOther &&
            FrameHint::classify_vgpu_role("ImageReader-117") == FrameHint::VgpuRole::kOther &&
            FrameHint::classify_vgpu_role("mali-event-hand") == FrameHint::VgpuRole::kOther,
        "kVgpu sub-roles rank control/ring0, lanes, support/driver workers and queues");
}

void test_active_vgpu_evicts_sleeping_queues_without_idle_churn() {
  Fake fake;
  g = &fake;
  fake.self = 10;
  fake.threads = {10, 11};
  FrameHint hint(seam_say, test_seams(), &fake);
  auto has_tid = [](const std::vector<int32_t>& tids, int32_t want) {
    return std::find(tids.begin(), tids.end(), want) != tids.end();
  };
  fake.now = 1000000000;
  hint.report(5000000, 8333333, true, true);

  // Boot settles with 6 core threads (10..15), rvg-control (16), 4 excluded compile workers
  // (90..93), and 30 low-TID daemon rvg-queue-* threads (100..129) that ran briefly during boot.
  std::vector<FrameHint::Thread> snap = {
      {10, "display-link-rx", 4}, {11, "reims-vgpu.wind", 6}, {12, "m2v-submit", 8},
      {13, "m2v-complete", 7},    {14, "gpu-service", 5},     {15, "display-link", 3},
      {16, "rvg-control", 9},
  };
  for (int32_t tid = 90; tid <= 93; ++tid)
    snap.push_back({tid, "rvg-compile-" + std::to_string(tid - 90), 50});
  for (int32_t tid = 100; tid < 130; ++tid)
    snap.push_back({tid, "rvg-queue-" + std::to_string(tid - 100), static_cast<uint64_t>(10 + tid - 100)});
  auto step = [&]() {
    fake.now += 2000000000;
    hint.offer_threads(snap);
    hint.report(5000000, 8333333, true, true);
  };

  step();
  check(fake.sets == 1 && fake.set_to.back().size() == 32 &&
            has_tid(fake.set_to.back(), 16) && has_tid(fake.set_to.back(), 100) &&
            has_tid(fake.set_to.back(), 124) && !has_tid(fake.set_to.back(), 125) &&
            !has_tid(fake.set_to.back(), 90),
        "initial 32-thread session records baseline ticks and excludes kLibrary workers");

  // Two idle windows with 1-tick quantization rollover on unheld queues (125..129): zero churn.
  for (int window = 0; window < 2; ++window) {
    for (FrameHint::Thread& t : snap)
      if (t.tid >= 125 && t.tid < 130) t.ticks += 1;
    step();
  }
  check(fake.sets == 1, "single-tick idle rollover across windows does not churn setThreads");

  // 120 Hz drag: backboardd spawns high-TID rvg-lane-* and rvg-ring0-* workers (including a
  // brand-new 0-tick lane) and wakes its existing high-TID rvg-queue-28 (tid 128).
  for (FrameHint::Thread& t : snap)
    if (t.tid == 128) t.ticks += 12;
  for (const auto& w : {FrameHint::Thread{4201, "rvg-lane-0x1000", 18}, {4202, "rvg-lane-0x2000", 20},
                        {4203, "rvg-ring0-1", 7}, {4204, "rvg-lane-0x3000", 0}})
    snap.push_back(w);
  step();
  const auto& active_set = fake.set_to.back();
  bool core_intact = true;
  for (int32_t tid = 10; tid <= 16; ++tid)
    if (!has_tid(active_set, tid)) core_intact = false;
  check(fake.sets == 2 && active_set.size() == 32 && core_intact &&
            has_tid(active_set, 4201) && has_tid(active_set, 4202) &&
            has_tid(active_set, 4203) && has_tid(active_set, 4204) &&
            has_tid(active_set, 128) && !has_tid(active_set, 124),
        "active foreground lanes, ring0 and busy queue evict sleeping boot-time rvg-queue-* threads");

  // Drag ends: 0 new ticks on all threads, then 1-tick noise on evicted queues (120..124).
  step();
  for (FrameHint::Thread& t : snap)
    if (t.tid >= 120 && t.tid <= 124) t.ticks += 1;
  step();
  check(fake.sets == 2, "returning to idle keeps promoted foreground workers warm without setThreads churn");
}

void test_same_tid_activity_and_tier_precedence() {
  static std::unordered_map<int32_t, FrameHint::VgpuRole> roles;
  static std::unordered_map<int32_t, uint64_t> ticks;
  auto make_seams = []() {
    auto seams = test_seams();
    seams.vgpu_role = [](int32_t tid) { return roles[tid]; };
    seams.thread_ticks = [](int32_t tid, uint64_t* out) {
      auto it = ticks.find(tid);
      return it != ticks.end() && (*out = it->second, true);
    };
    return seams;
  };

  // 6-cap device with 5 core threads (self + window + 3 kFrame) leaves 1 kVgpu slot.
  {
    Fake fake;
    g = &fake;
    fake.self = 10, fake.window = {11}, fake.frame = {12, 13, 14};
    fake.vgpu = {150, 200, 3500, 3600, 3700};
    fake.threads = {10, 11, 12, 13, 14, 150, 200, 3500, 3600, 3700};
    fake.cap = fake.refuse_above = 6;
    roles = {{150, FrameHint::VgpuRole::kControl}, {200, FrameHint::VgpuRole::kQueue},
             {3500, FrameHint::VgpuRole::kQueue},  {3600, FrameHint::VgpuRole::kOther},
             {3700, FrameHint::VgpuRole::kLane}};
    ticks = {{150, 50}, {200, 50}, {3500, 50}, {3600, 0}, {3700, 0}};
    FrameHint hint(seam_say, make_seams(), &fake);
    second(hint);
    check(fake.asked == std::vector<size_t>({10, 6}) &&
              fake.made.back() == std::vector<int32_t>({10, 11, 12, 13, 14, 150}),
          "6-cap fallback preserves all core threads and picks initial kControl first");

    // Busy kLane (3700) overtakes idle kControl (150) and is not evicted by old idle kControl at idle.
    ticks[3700] += 10;
    second(hint);
    second(hint);
    check(fake.sets == 1 && fake.set_to.back() == std::vector<int32_t>({10, 11, 12, 13, 14, 3700}),
          "active kLane overtakes sleeping kControl");
    second(hint);
    second(hint);
    check(fake.sets == 1, "held kLane is not evicted by an old idle kControl when returning to idle");

    // Busy kOther (3600) overtakes kLane (3700) and stays warm at idle despite unheld kControl/kLane.
    ticks[3600] += 15;
    second(hint);
    second(hint);
    check(fake.sets == 2 && fake.asked == std::vector<size_t>({10, 6}) &&
              fake.set_to.back() == std::vector<int32_t>({10, 11, 12, 13, 14, 3600}),
          "same-TID activity promotes busy kOther at the accepted cap without displacing core tiers");
    second(hint);
    second(hint);
    check(fake.sets == 2, "idle transition preserves held kOther without ping-ponging back to idle kControl");

    // While 3600 stays alive and held (delta = 0), recycle tid 200 (prev = 50) to 1 (< kPromoteTickDelta)
    // to prove no unsigned underflow, then recycle tid 3500 (prev = 50) to 3 (>= kPromoteTickDelta).
    ticks[200] = 1;
    second(hint);
    second(hint);
    check(fake.sets == 2, "recycled TID with 1 tick does not underflow or displace held worker");
    ticks[3500] = 3;
    second(hint);
    second(hint);
    check(fake.sets == 3 && fake.set_to.back() == std::vector<int32_t>({10, 11, 12, 13, 14, 3500}),
          "recycled TID with >= 2 ticks promotes cleanly over held idle worker");

    // All kVgpu exit: vgpu_ticks_ clears so a later respawn on tid 3500 (kQueue, ticks = 4 vs old 3)
    // gets delta = 4 (Band 0, beating idle kControl 150) instead of stale delta = 4 - 3 = 1.
    fake.threads = {10, 11, 12, 13, 14, 900};
    ticks.clear();
    second(hint);
    second(hint);
    fake.threads = {10, 11, 12, 13, 14, 150, 3500, 900};
    ticks = {{150, 0}, {3500, 4}};
    second(hint);
    second(hint);
    check(fake.set_to.back() == std::vector<int32_t>({10, 11, 12, 13, 14, 3500}),
          "clearing vgpu_ticks_ when all kVgpu exit avoids stale baseline on later TID reuse");
  }

  // 5-cap device where self + kWindow + kFrame fill all 5 slots: hot kVgpu never displaces them.
  {
    Fake fake;
    g = &fake;
    fake.self = 10, fake.window = {11}, fake.frame = {12, 13, 14}, fake.vgpu = {4200};
    fake.threads = {10, 11, 12, 13, 14, 4200};
    fake.cap = fake.refuse_above = 5;
    roles = {{4200, FrameHint::VgpuRole::kLane}}, ticks = {{4200, 0}};
    FrameHint hint(seam_say, make_seams(), &fake);
    second(hint);
    ticks[4200] = 100;
    second(hint);
    second(hint);
    check(fake.made.back() == std::vector<int32_t>({10, 11, 12, 13, 14}) && fake.sets == 0,
          "hot kVgpu never displaces self, kWindow or kFrame on a 5-cap device");
  }
}

void test_refused_same_tid_rotation_keeps_session_size() {
  static std::unordered_map<int32_t, FrameHint::VgpuRole> roles;
  static std::unordered_map<int32_t, uint64_t> ticks;
  auto make_seams = []() {
    auto seams = test_seams();
    seams.vgpu_role = [](int32_t tid) { return roles[tid]; };
    seams.thread_ticks = [](int32_t tid, uint64_t* out) {
      auto it = ticks.find(tid);
      return it != ticks.end() && (*out = it->second, true);
    };
    return seams;
  };
  auto setup = [](Fake& fake) {
    fake.self = 10;
    fake.window = {11};
    fake.frame = {12, 13, 14, 15};
    fake.vgpu = {16};
    fake.threads = {10, 11, 12, 13, 14, 15, 16};
    roles = {{16, FrameHint::VgpuRole::kControl}};
    ticks = {{16, 10}};
    for (int32_t tid = 100; tid <= 130; ++tid) {
      fake.vgpu.push_back(tid);
      fake.threads.push_back(tid);
      roles[tid] = FrameHint::VgpuRole::kQueue;
      ticks[tid] = 10;
    }
  };
  auto has_tid = [](const std::vector<int32_t>& tids, int32_t want) {
    return std::find(tids.begin(), tids.end(), want) != tids.end();
  };

  // With setThreads: a refused same-TID activity rotation retains the existing 32-thread session
  // instead of halving down to 16 and getting stuck at 16 on subsequent refreshes.
  {
    Fake fake;
    g = &fake;
    setup(fake);
    FrameHint hint(seam_say, make_seams(), &fake);
    second(hint);
    check(fake.made.size() == 1 && fake.made[0].size() == 32,
          "initial session starts at 32 threads before activity rotation");

    fake.refuse_above = 16;
    ticks[128] += 12;
    second(hint);
    second(hint);
    check(fake.sets == 1 && fake.set_to[0].size() == 32 && fake.closes == 0,
          "refused same-TID rotation does not shrink an intact 32-thread session");
    check(logged("was refused") == 1, "refused rotation logs refusal once");

    fake.refuse_above = static_cast<size_t>(-1);
    ticks[129] += 12;
    second(hint);
    second(hint);
    check(fake.sets == 2 && fake.set_to.back().size() == 32 && has_tid(fake.set_to.back(), 129),
          "subsequent same-TID rotation keeps all 32 slots instead of shrinking to 16");
  }

  // Without setThreads (API 33): the previous session was closed, so refusal still falls back.
  {
    Fake fake;
    g = &fake;
    setup(fake);
    auto seams = make_seams();
    seams.set_threads = nullptr;
    FrameHint hint(seam_say, seams, &fake);
    second(hint);
    fake.refuse_above = 16;
    ticks[128] += 12;
    second(hint);
    second(hint);
    check(fake.closes == 1 && fake.asked == std::vector<size_t>({32, 32, 16}) &&
              fake.made.back().size() == 16,
          "without setThreads, a refused same-TID recreate still falls back after closing the old session");
  }
}

}  // namespace

int main() {
  test_frame_policy();
  test_timeout_samples();
  test_thread_cap();
  test_placement_snapshot();
  test_cap_after_refusal();
  test_refused_then_smaller();
  test_no_retry_while_threads_stand();
  test_all_refused_is_not_retried();
  test_no_hal_is_not_retried();
  test_no_rate_but_session_taken();
  test_growth_after_a_session();
  test_recreate_without_set_threads();
  test_frame_threads_prioritized();
  test_workload_increase_on_idle_resume();
  test_sparse_resume();
  test_vgpu_threads_above_host_and_workers();
  test_decoder_name();
  test_library_threads_excluded_at_all_counts();
  test_live_tid_retry_on_transient_exit();
  test_concurrent_rename_during_adpf_selection();
  test_driver_and_display_reader_classification();
  test_parse_proc_stat();
  test_active_vgpu_evicts_sleeping_queues_without_idle_churn();
  test_same_tid_activity_and_tier_precedence();
  test_refused_same_tid_rotation_keeps_session_size();
  if (failures) {
    fprintf(stderr, "%d failed\n", failures);
    return 1;
  }
  printf("all passed\n");
  return 0;
}
