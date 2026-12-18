# iDroid Ultimate — 上游 PR 整合报告

本分支（`ultimate`）基于上游 [tiann/iDroid](https://github.com/tiann/iDroid) 的 `main` @ `d3be70f`（v0.10 之后），把 2026-12-18 快照时仍处于打开状态、经自动化审查与冲突检查后确认可安全合入的拉取请求整合在一起，并完成 fork 品牌化与本地构建。

- Fork 仓库：<https://github.com/xukai1567-stack/iDroid>
- 基线：`tiann/iDroid` `d3be70f`（Attach disk images (.dmg, sparse) in the macOS guest (#2764)）
- 快照数据：1473 个历史 PR 中 126 个仍打开；已合并 44 个可无冲突合入的开放 PR。

## 1. 整合结果

- **44 个上游 PR 合入**（均为 `--no-ff --signoff` 合并提交，保留原作者历史），合计约 **+8,948 / -646 行**，涉及约 148 个文件改动计数（按 PR 累加，含交叉）。
- 其中 35 个带 `codex-review:pass`，其余为 `changes` / `evidence` / `limit` 但改动小、边界清晰、与主线无冲突的实用修复（例如日志导出、麦克风回声消除、Auto-PiP、西班牙语翻译、站点更新、jemalloc）。
- 主线编译验证：`scripts/build.sh`（ikernel，C++20）与 `scripts/build-fwprep.sh android`（Go + cgo）均从整合后的源码成功构建；APK 的 Java 源码（plain javac + d8）编译打包成功。

### 已合入的上游 PR（按编号）

| PR | 标题 | 规模 | codex-review |
| --- | --- | --- | --- |
| [#2204](https://github.com/tiann/iDroid/pull/2204) | sign: re-sign an app whose entitlements are XML-only | +41/-10 | changes,limit |
| [#2426](https://github.com/tiann/iDroid/pull/2426) | fwprep: replace a zero-filled preferences.plist instead of failing | +101/-0 | pass |
| [#2489](https://github.com/tiann/iDroid/pull/2489) | panel: enable echo cancellation on the guest microphone | +24/-0 | evidence |
| [#2802](https://github.com/tiann/iDroid/pull/2802) | app: refresh auto-PiP when the panel regains top-resumed state | +8/-0 | evidence |
| [#2849](https://github.com/tiann/iDroid/pull/2849) | app: report failed iOS folder listings instead of returning an empty directory | +13/-1 | evidence |
| [#2984](https://github.com/tiann/iDroid/pull/2984) | app: add 'Save logs to files' option using ACTION_CREATE_DOCUMENT | +76/-0 | changes |
| [#3015](https://github.com/tiann/iDroid/pull/3015) | gpu: fail unsupported viewport coordinates before buffer submission | +440/-0 | pass |
| [#3020](https://github.com/tiann/iDroid/pull/3020) | test(gpu): preserve alpha-reference bits and ordinary pipeline pixels | +157/-0 | pass |
| [#3065](https://github.com/tiann/iDroid/pull/3065) | gpu-host: check Submit detach before waiting for its reply | +57/-17 | pass |
| [#3073](https://github.com/tiann/iDroid/pull/3073) | kernel: recover the optional TCP speaker listener after address conflicts | +166/-7 | pass |
| [#3081](https://github.com/tiann/iDroid/pull/3081) | gpu: rank active vGPU workers ahead of idle queues in FrameHint | +579/-42 | pass |
| [#3085](https://github.com/tiann/iDroid/pull/3085) | gpu: keep earlier image releases ahead of later GPU waits | +213/-0 | pass |
| [#3087](https://github.com/tiann/iDroid/pull/3087) | app: honor selected CPU refresh at or above the panel allowance | +30/-2 | evidence |
| [#3088](https://github.com/tiann/iDroid/pull/3088) | gpu: recheck idle retirement after its unlocked wait | +432/-0 | pass |
| [#3093](https://github.com/tiann/iDroid/pull/3093) | iokit: parse IOSurface XML real values like binary doubles | +35/-7 | pass |
| [#3130](https://github.com/tiann/iDroid/pull/3130) | fwprep: test writeIdentity and macos.go's pure helpers | +562/-0 | pass |
| [#3152](https://github.com/tiann/iDroid/pull/3152) | gpu-host: offer an opt-in direct display link to the launching app | +284/-43 | pass |
| [#3157](https://github.com/tiann/iDroid/pull/3157) | iokit: retain event-free CPU scaler fallback without a live GPU host | +360/-18 | pass |
| [#3168](https://github.com/tiann/iDroid/pull/3168) | scaler: identify rejected transfer boundaries in opt-in logs | +183/-6 | pass |
| [#3170](https://github.com/tiann/iDroid/pull/3170) | camera: share one presentation time across a source frame's outputs | +80/-8 | pass |
| [#3177](https://github.com/tiann/iDroid/pull/3177) | kernel: map high QoS and real-time thread policies to Linux nice | +740/-71 | pass |
| [#3178](https://github.com/tiann/iDroid/pull/3178) | ipc: index ready port-set members in O(1) | +861/-85 | pass |
| [#3179](https://github.com/tiann/iDroid/pull/3179) | kevent: track active knotes per kqueue for O(active) collect | +1112/-75 | pass |
| [#3181](https://github.com/tiann/iDroid/pull/3181) | memobj: preserve holes in first anonymous snapshots | +385/-4 | pass |
| [#3219](https://github.com/tiann/iDroid/pull/3219) | app: enable RenderBox GPU rendering by default on full-floor system drivers | +45/-7 | pass |
| [#3225](https://github.com/tiann/iDroid/pull/3225) | perf(gpu): scale reims-vgpu compile pool up to six threads on 8+ core hosts | +87/-0 | pass |
| [#3226](https://github.com/tiann/iDroid/pull/3226) | perf(gpu-host): deprioritize background shader compile workers to nice +4 | +119/-16 | pass |
| [#3237](https://github.com/tiann/iDroid/pull/3237) | bsd: preserve Mac file quarantine properties on copies | +140/-0 | pass |
| [#3247](https://github.com/tiann/iDroid/pull/3247) | kernel: mach_wait_until no longer wraps a far deadline into a short sleep | +21/-1 | pass |
| [#3254](https://github.com/tiann/iDroid/pull/3254) | fix(triage): separate refused reboots and unexpected exits | +18/-5 | pass |
| [#3255](https://github.com/tiann/iDroid/pull/3255) | fix(panel): keep listen WAVs within the requested duration | +48/-4 | pass |
| [#3257](https://github.com/tiann/iDroid/pull/3257) | kernel/memobj: keep the maps snapshot across changes elsewhere | +150/-8 | pass |
| [#3260](https://github.com/tiann/iDroid/pull/3260) | app: translate new Mac resolution settings into Spanish | +5/-0 | pass |
| [#3265](https://github.com/tiann/iDroid/pull/3265) | app: fix Spanish strings that were cut off or misleading | +4/-4 | pass |
| [#3275](https://github.com/tiann/iDroid/pull/3275) | kernel/path: fall back to atomic copy for hard links in app containers | +62/-6 | changes |
| [#3288](https://github.com/tiann/iDroid/pull/3288) | app: add Auto native 1:1 mode to iPhone Interface size | +143/-15 | pass |
| [#3291](https://github.com/tiann/iDroid/pull/3291) | kernel: return EFAULT for NULL guest paths | +44/-0 | pass |
| [#3292](https://github.com/tiann/iDroid/pull/3292) | app, fwprep: mirror Android Wi-Fi state in the macOS guest | +230/-45 | pass |
| [#3296](https://github.com/tiann/iDroid/pull/3296) | kernel/bsd_net: track AF_UNIX SOCK_DGRAM fds in bitset to avoid per-packet getsockopt | +170/-7 | changes |
| [#3297](https://github.com/tiann/iDroid/pull/3297) | tests/host/aiotest: add TMPDIR fallback and aio_suspend BlockingGuard regression test | +55/-4 | pass |
| [#3300](https://github.com/tiann/iDroid/pull/3300) | gpu: build PanVK into the APK | +144/-69 | changes |
| [#3303](https://github.com/tiann/iDroid/pull/3303) | kernel/bsd_fs: avoid heap allocations in poll/select and reject negative select timeouts | +42/-15 | pass |
| [#3304](https://github.com/tiann/iDroid/pull/3304) | gpu: use jemalloc in libreims_vgpu on Android | +338/-6 | pass |
| [#3309](https://github.com/tiann/iDroid/pull/3309) | site: version 0.10's facts, a sharing picture, the demo video, and fixes for search | +144/-38 | evidence |

### 主题分布

- **内核 / ikernel**：kevent 活动 knotes O(active) 收集（#3179）、Mach port-set 就绪成员 O(1) 索引（#3178）、高 QoS 与实时线程策略映射到 Linux nice（#3177）、memobj 匿名快照保留空洞与 maps 快照（#3181/#3257）、`mach_wait_until` 远期限不再回绕（#3247）、NULL 路径返回 EFAULT（#3291）、AF_UNIX SOCK_DGRAM fd 位图追踪（#3296）、poll/select 减少堆分配并拒绝负超时（#3303）、Mac quarantine 属性保留（#3237）、硬链接原子拷贝回退（#3275）、TCP 扬声器监听恢复（#3073）、CPU scaler 回退与日志（#3157/#3168）、IOSurface XML 实数解析（#3093）、triage 修正（#3254）。
- **GPU / reims-vgpu / gpu-host**：FrameHint 活跃 worker 优先（#3081）、镜像释放优先于后续等待（#3085）、空闲回收复查（#3088）、编译线程池扩到 6 线程（#3225）、后台 shader 编译降优先级（#3226）、jemalloc（#3304）、PanVK 打进 APK（#3300）、Submit detach 检查（#3065）、opt-in 直连 display link（#3152）、viewport transform 拒绝与测试（#3015/#3020）。
- **Android 面板**：日志导出到文件（#2984）、重获 top-resumed 刷新 Auto-PiP（#2802）、文件夹列出失败上报（#2849）、按面板上限遵循 CPU 刷新率（#3087）、RenderBox GPU 渲染默认启用（#3219）、Auto native 1:1 iPhone 界面尺寸（#3288）、麦克风回声消除（#2489）、WAV 监听时长上限（#3255）、西语翻译修正（#3260/#3265）。
- **fwprep / 网络 / 其他**：Wi-Fi 状态镜像到 macOS guest（#3292）、零填充 preferences.plist 替换（#2426）、fwprep 测试（#3130）、camera 帧共享呈现时间（#3170）、XML-only entitlements 重签（#2204）、aiotest TMPDIR 回退（#3297）、站点 0.10 更新（#3309）。

## 2. 整合过程中修复的真实冲突与编译问题

1. **GPU 补丁序列并集冲突**（#3020 / #3225 / #3304 合入时 `gpu/patches/reims-vgpu/series` 冲突）：按主线顺序为基、把三个 PR 各自新增的补丁插回，逐一核对补丁文件存在，series 由 53 行扩到 56 行。
2. **reims-vgpu 补丁 0056 应用冲突**（#3015 的测试补丁与已更新的 `render.rs` 测试模块上下文冲突）：保留 HEAD 的 alpha-reference 测试，同时把上游新增的 `viewport_transform_default_preserves_the_viewport_and_reports_disabled_on_vulkan` 测试完整插入其后，两个测试都保留，`git am` 走完 56 个补丁。
3. **Go 编译错误**：合并 #3292 与 #2426 后 `wifi.go` 与 `hfs.go` 都定义了 `allZero`，且语义不同（前者空串为 false，后者为 true）。把 Wi-Fi 版本重命名为 `allZeroNonEmpty` 并更新其唯一调用点，避免语义被悄悄改变。
4. **Java 编译错误**：`SettingsActivity.java` 两处 `logsDetail.setText(R.string.logs_failed, ...)` 误用非格式化重载；改为 `getString(R.string.logs_failed, ...)`，与合并后的格式化字符串资源一致。
5. **#3179 测试清单冲突**：`scripts/test-host.sh` 三处与 `scripts/test_host_wrapper.py` 一处均为测试列表并排追加，取并集保留 `qosnicetest` 与 `keventactivetest`，并补齐 shell `fi`；`sh -n` 与 Python AST 解析通过。
6. **构建环境适配**（仅本机 `build/env.sh`，不入库）：Go 的 GOPATH/GOMODCACHE/GOCACHE 指向 workspace 内；没有 Xcode 的 Metal 工具链，因此 GPU 库通过 `RVG_COMMITTED_METALLIBS=1` 使用上游仓库自带的已编译 metallibs。

## 3. 品牌化（TRADEMARKS.md §7(e)）

上游许可证（GPL-3.0-or-later）第 7(e) 条要求修改版不得沿用原名、原包名与原图；本 fork 已全部改名：

- 应用名：`iDroid Ultimate`（AndroidManifest `android:label`、欢迎页 `welcome_title`）
- 包名 / Java 包 / JNI 符号：`io.github.xukai1567.idroid`（原 `dev.idroid.panel`），197 个跟踪文件中的引用同步更新；JNI 符号 `io_github_xukai1567_idroid`。
- 启动器图标、单色图标与开机动画配色：由原绿色 `#3DDC84` 改为紫色 `#8B5CF6`，经 `tools/gen_logo.py` 重新生成；`BootAnimation.java` 同步。
- 更新检查指向 fork 仓库 `xukai1567-stack/iDroid`（上游 release 源不适用于本构建；若 fork 尚未发布 release，更新检查将找不到新版本，属预期）。
- 保留上游 LICENSE、NOTICES 与署名；提交均带 `Signed-off-by`（DCO）。

## 4. 构建说明与产物

- 工具链：Temurin JDK 17、Android SDK platform `android-37.0`、build-tools `37.0.0`（aapt2 / d8 / zipalign / apksigner）、NDK r29、CMake 4.1.2 + Ninja、Go 1.27.5、Rust nightly-2026-11-03 + `aarch64-linux-android` target，全部解压在 `build/toolchain/`（gitignored）。
- `scripts/build.sh` → `build/android/ikernel` 由合并后的内核源码编译（含 #3179 等内核优化）。
- `scripts/build-fwprep.sh android` → `build/android/fwprep` 由合并后的 Go 源码交叉编译（含 #2426/#3130/#3292 等）。
- `scripts/build-apk.sh`：`app/src` 纯 Java（含所有合入的面板改动）+ JNI `display.c/video.c` 经 NDK 29 编译，打包为 debuggable APK，`build/debug.keystore` 调试签名。
- **iOS 侧与驱动预编译件**：本机为 x86_64 macOS 且只有 Command Line Tools（无 Xcode / iOS SDK / Metal 工具链），无法重新编译 arm64e iOS 组件、iOS Metal bundle（reims-graphics.bundle / watch / mac）、音频驱动与 Turnip/Mesa 驱动。这些条目（assets/gpu*、assets/audio*、assets/daemons*、assets/share、assets/camera、libidroid_vulkan.so、libvulkan_freedreno.so、hook 库）取自上游官方 `iDroid-beta.apk`（2026-12-14 构建）作为本机构建占位预编译件；上游 CI 在 self-hosted Xcode runner 上用同仓库 `scripts/build-{camera,audio,installer,dns,location}.sh` 与 `scripts/build-gpu.sh bundle/driver` 生成，源码未改。
- 因此：**内核、Android 应用、fwprep、以及从源码重建的 GPU host 库反映整合后的代码；iOS 侧宿主组件与 Vulkan 驱动二进制是上游 beta 的构建产物**。若需 100% 从源码出包，请在带 Xcode 27.2 的 macOS 与含 Mesa 构建依赖的 Linux 环境运行上游 `.github/workflows/apk.yml`。
- **GPU 栈构建结果**：`scripts/build-gpu.sh lib` 从整合后的 `work/src/reims-vgpu`（56 个补丁全部应用，#3015 测试已合入）成功编译出 `libreims_vgpu.so`（含 #3304 jemalloc）；`scripts/build-gpu.sh host` 从合并后的 `gpu/host` 源码（含 #3065/#3081/#3085/#3088/#3152/#3225/#3226）成功编译出 `gpu-host`，并打包进 APK 为 `libgpuhost.so`、`libreims_vgpu.so`、`libreims_vgpu_compile.so`。
- **驱动说明**：`build/gpu/driver` 使用的是上游 beta APK 中预编译的 `libidroid_vulkan.so`、`libvulkan_freedreno.so` 与 adrenotools hook 库。因此 #3300（把 PanVK 编进驱动）与 #3304 的 Android 驱动侧链接结果**未**体现在该预编译驱动里，`libvulkan_panfrost.so` 不存在；Turnip 路径可用，PanVK 需按上游 workflow 在 Linux 重建驱动后才能获得。GPU host 与 reims-vgpu 库同源于本分支，iOS Metal bundle 为上游 beta 预编译产物。

## 5. 未纳入的 PR 及原因

快照时 126 个开放 PR，合入 44 个，其余 82 个未合入：

- **草稿（5 个，未请求合并）**：#2967、#2463、#2844、#2818、#2790。
- **自动化审查报错、未获通过结论（9 个）**：#3114、#3113、#3110、#3109、#3080、#2977、#2960、#2456、#2274（含 `codex-review:error`，部分同时与主线冲突）。
- **与主线或其他已合入 PR 真实冲突（数十个，CONFLICTING/DIRTY）**：蓝牙发现与配对系列（#3271/#3009/#2980/#2506）、USB usbmuxd bridge（#3189）、双网卡路由（#3306）、iOS 外接键鼠手柄（#937）、备份恢复（#608）、Dynamic Island（#1412）、Apple Services 遥测式集成（#2294）、大量 reims-vgpu 深层优化（#3171/#3172/#3173/#3186/#3139/#3232/#3258/#3216/#3204/#3116/#3301 等）、内核特性（#3121/#3174/#3215/#3010 等）、macOS 27.3 guest（#2990）、iPhone Duo（#2456）、持久设备身份（#2902）、custom camera（#2807）等。这些 PR 体量大且与本次并集的 GPU 补丁序列/内核代码互相依赖，需要逐个人工重组与真机验证，强行合入会破坏构建或语义，留待上游作者 rebase。
- **仅带 evidence/limit、体量大或设备/root 专用而未采纳**：#3308（vivo V2256A 专用横屏，+2190）、#3245（需要 root 的 CPU/GPU boost）、#3095（display 刷新率 evidence/limit）、#2855/#2839/#2808/#2681/#2529/#2511/#2206/#2197/#2165/#1376/#401 等。
- **等待状态或未达合并门槛**：#3310（MERGEABLE 但 UNSTABLE/PENDING）、#3154（`codex-review:pass` 但 `gpu/host/frame_hint.hpp` 与已合入的 #3081 冲突，语义重叠需上游 rebase）、#3301/#3258/#3216 等 pass 但与主线冲突的 GPU 补丁。
- **说明**：未对 126 个 PR 的每条评论、review 建议逐条手工改写；自动化审查标签（pass/changes/evidence/limit/error）作为筛选依据，核心可合并修复已全部吸收，并对整合产生的 4 处真实代码冲突做了最小化修复。

## 6. 验证与已知限制

- 已验证：`git` 提交历史完整含 DCO；`scripts/build.sh` 退出 0；`scripts/build-fwprep.sh android` 退出 0；`scripts/build-apk.sh` 退出 0；APK 用 `apksigner verify` 校验、`aapt2 dump badging` 核对包名/版本/应用名、`unzip -l` 核对条目。
- 未验证：没有 arm64 Android 真机/模拟器，未运行 `tests/` 真机用例、未实际启动 iOS 用户态；GPU 源码库在无 Xcode 环境下未运行其 Rust 测试。合入的内核/GPU 性能改动建议在真机上按上游 `scripts/test-gpu.sh`、`scripts/test-guest.sh` 回归。
- 该 APK 为调试签名、版本名 `1.0-ultimate`，用于自用与测试；重新分发请遵守 GPL-3.0-or-later 与 TRADEMARKS.md。

## 7. 复现 / 回滚

```sh
# 从 fork 获取
git clone -b ultimate https://github.com/xukai1567-stack/iDroid.git
# 本机构建（工具链需已就位，参考 scripts/build.sh / build-apk.sh 的环境变量）
source build/env.sh && scripts/build.sh && scripts/build-fwprep.sh android && VERSION_NAME=1.0-ultimate scripts/build-apk.sh
```

- 回滚到纯净上游：`git checkout d3be70f`（或上游 `main` 最新）；品牌化改动集中在 `5d75741`，编译修复在 `4502c96`。
- 每个上游 PR 均为独立 merge commit，可按需 `git revert -m 1 <sha>` 摘除单个 PR。
