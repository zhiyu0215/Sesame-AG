# AGENTS.md

## 项目现状
- `dev` 分支已整体迁移到 **libxposed API 102**（禁止调用 `de.robv.android.xposed`）。
- 包名：`io.github.aoguai.sesameag`。

## 构建留痕约定（每次构建必须遵守）
- **README 更新日志**：每次构建（上游同步 / 自定义改动 / 回退）都要在 `README.md` 按现有模板新增一条：`## YYYY-MM-DD` → `### \`vX.Y.Z-YYYYMMDD-<短哈希>\` · HH:MM 构建` → 核心改动条目。日期段倒序，只写核心重点。
- **构建说明只体现本次变更且精简**：`build-sesame-ag.yml` 自动取「上一个 Release 标签 → 本次 HEAD」的本仓库自有提交（`--not upstream/dev`，排除上游同步内容）列为「✨ 本次新增 / 修复」，上游同步提交单独列为「📥 上游同步更新」。两段都经 `customizations/ci/format_changes.py` 统一精简：去哈希、去 `[skip ci]`、过滤 `merge`/`chore`/`ci`/`docs`/`style`/`test` 等杂项、去重、单条超 72 字截断、最多 12 条并追加「… 等共 N 项」。**不维护累积功能清单**，提交信息即构建说明来源，须写清 `feat(scope):` / `fix(scope):`，只写核心内容。

## 风控日志（日志中心-技术排障）
- 通道 `risk`（`LogChannel.RISK`）由 `customizations/risklog/RiskLog.kt` 提供，`apply.sh` 复制到 `util/`；`LogCatalog`/`Log.kt` 的注册走幂等补丁。
- 所有风控命中统一调 `RiskLog.record(kind, source, handled, detail)`，不直接写 `Log.risk`；模块/功能上下文由 `TaskFlow` 执行期 `RiskLog.enterFlow(moduleName, flowName)` 注入。
- **上下文必须跨线程**：验证码/风控回调由目标应用主线程触发，与执行任务的工作线程不共享 ThreadLocal，只读线程栈会得到 null 并显示「未知模块 / 未知功能」。`RiskLog` 因此额外保留 `@Volatile fallbackContext`（`enterFlow` 时刷新，close 时刻意不清空，因为弹窗常在 query 返回后才出现），`currentContext()` 先取线程栈、再回退到它。
- “人气太旺啦”走 XLight 217/61002。上游 `RpcOfflineRisk.isAdTrafficRisk` 原先要求**同一对象**上 `retCode==217 && sspErrorCode==61002`，而真实响应里风控码常落在 `code`/`resultCode`/`errorCode` 且嵌在 `resData` 中，导致**从不命中**（日志里只有滑块/拼图）。已改为按 `extractCode` 的字段集合递归匹配、任一码命中即算，并纳入 `_taskFlowStopObject`；`apply.sh` 有对应幂等补丁（marker `matchesAdTrafficCode`）。
- 各模块判定处仍需显式调用 `RiskLog.record(RiskKind.AD_TRAFFIC, ...)`：`AntOrchard`/`AntStall` 已就位，且都以 `isAdTrafficRisk` 把关，修好该函数后即会正常记录。
- `apply.sh` 的补丁已全部改为幂等（`patch_idempotent`）：源码树已应用过时打印「⏭ 跳过」，可重复执行。
- **坑**：本仓库提交的是「已打补丁」的源码树，CI 仍会再跑一次 `apply.sh`。任何非幂等补丁都会叠加出重复 `@JvmStatic`/`@JvmOverloads`（`This annotation is not repeatable`）或重复函数（`Conflicting overloads`）导致构建失败。新增修改型补丁必须用 `patch_idempotent` + 唯一 marker，禁止用裸 `patch()`。

## 验证码迁移（自动验证/滑动/拼图）
- 以 `customizations/` 补丁方式维护：`customizations/apply.sh` 在 GitHub Actions 构建前应用。
- 原因：`build-sesame-ag.yml` 用 `git merge upstream/dev -X theirs` 同步上游，源码树的直接改动会在冲突时被上游覆盖，因此迁移只能走构建时补丁。
- 补丁分两类：新增文件放 `customizations/captcha/`（cp 落盘）；修改型文件（Log/Toast/TimeUtil/BaseModel/ApplicationHook/SmartSchedulerManager）在 apply.sh 内用锚点替换，锚点失效会显式报错。

## 滑块/拼图验证的触摸注入（root/Shizuku 优先）
- 三档优先级：**root/Shizuku shell 注入 → `Instrumentation.sendPointerSync` → 本地直接派发（DIRECT）**。
- **root/Shizuku 通道（`RootTouchBridge.java` + `RootSwipe.java`）**：hook 代码跑在目标应用进程，通过绑定 Sesame-AG 的 `CommandService`（`action=io.github.aoguai.sesameag.action.BIND_COMMAND_SERVICE`，`enforceTrustedCaller()` 已放行目标 uid）拿到 root/Shizuku shell，执行 `input` 命令注入。这是**唯一**能真正拿到 `isTrusted=true` 的路径。
  - 绑定必须在主线程（`ServiceConnection` 回调也回主线程）；`exec` 在后台线程，靠 `ICallback` 的 `CountDownLatch` 同步等待。
  - 注入命令**优先 `input swipe x1 y1 x2 y2 duration`**：单进程内完成 DOWN→MOVE→UP，`downTime` 一致，手势完整。**不要**默认用逐帧 `input motionevent`——每条命令是独立进程、`downTime` 各不相同，会被 InputManager 当作不同手势而丢弃 MOVE/UP。逐帧仅作 `input swipe` 失败后的回退（`RootSwipe` 已把轨迹抽稀到 8~14 帧，避免 fork 开销把总时长拖过 5 秒）。
- **`Instrumentation.sendPointerSync` 已证伪，实际不可用**（`TouchInjector` 保留只为兼容）：
  - `validateNotAppThread()` 禁止主线程调用，而 `PuzzleSwipe` 全程主线程 `postDelayed` → 一调即抛 `RuntimeException`，被 `catch (Throwable)` 吞掉降级；
  - 且需要 `INJECT_EVENTS`（`signature|privileged`，仅系统应用/root/shell 持有），本项目 Manifest 未声明、也无无障碍服务。**不要再把它当作可用方案**。
- **坐标语义**：`TouchInjector.send` 统一收**屏幕绝对坐标**；降级 DIRECT 时由 `send` 内部 `offsetLocation` 换算回视图内坐标，调用方**不要再减 `origin`**。`RootSwipe` 直接用屏幕绝对坐标喂 `input swipe`。
- **排查要点**：`PuzzleSwipe.begin` 会打印「开始拖动，方式=模拟真手指（root/Shizuku 注入）| 旧方案直接派发」，`finish` 打印「拖动结束：已递交/未递交（原因，方式=…）」，任何中止（`WINDOW_UNAVAILABLE`/`DOWN_REJECTED`/`CANCELLED`/`ROOT_*`）都会留痕。若这两条都没有，说明 `PuzzleSwipe.start` 根本没被调用，问题在识别阶段（`PuzzleCaptchaSolver` 的「第N次识别成功，开始拖动」）而非注入层。`RootTouchBridge` 绑定失败会在日志留「RootTouchBridge」tag 的原因。
- **「滑块验证方式」条目**：风控日志里「⚠️ 风控命中 | 滑块/拼图验证」之后紧跟一条 `🖐️ 滑块验证方式 | 模拟真手指滑动（root/Shizuku shell 注入）/旧方案直接派发（非真手指） | 结果=✅成功/❌失败 | 模块/功能 | 原因 | 详情`。由 `RiskLog.recordSwipeMode(...)` 写入，数据来自 `PuzzleSwipe.takeReport()`（`SwipeReport.realFinger` 取 `usedRoot || preferredChannel()==INSTRUMENTATION`）。**两处记录点必须成对调用**：`showResultToast`（验证弹窗）与 `reportManualForPage`（页面自带拼图），`takeReport()` 会清空，避免重复。日志文案一律中文，不要再往风控日志里塞 `INSTRUMENTATION`/`INPUT_FINISHED` 这类英文常量。
- **ROOT 通道（当前唯一能拿到 `isTrusted=true` 的路径）**：`RootTouchBridge` 在目标进程内绑定本应用的 `CommandService`（action `io.github.aoguai.sesameag.action.BIND_COMMAND_SERVICE`），调 `ICommandService.executeCommand(cmd, ICallback)` 让主进程用 `SafeRootShell`/`ShizukuShell` 执行 shell；`RootSwipe` 把轨迹转成 `input swipe x1 y1 x2 y2 duration`。
  - **必须优先 `input swipe`，不要先试逐帧 `input motionevent`**：`input motionevent` 每条命令是独立进程，`downTime` 各自生成，InputManager 可能当成不同手势而丢弃 MOVE/UP。`input swipe` 单进程内完成 DOWN→MOVE→UP，手势完整。
  - 代价：`input swipe` 轨迹是**直线匀速**，拟人曲线（过冲/回正）在 root 通道上会丢失；DIRECT 通道仍保留完整物理属性。
  - 绑定必须在主线程发起（`ServiceConnection` 回调也回主线程），`exec` 放后台线程，避免主线程 await 死锁。
  - **`bindService` 回调是异步的，发起绑定后不能立即读 `sService` 判定可用**——否则首次验证必然拿到 null 而退回旧方案，且 `usedRoot` 定型后不再重试。必须调 `RootTouchBridge.waitBound(1200L)` 等回调到达。绑定全流程都要留日志（开始绑定 / 已连接 / 未连接+原因），否则日志里搜不到 `RootTouchBridge` 根本无法排查。
- **已证伪：`Instrumentation.sendPointerSync` 不可用**。它有两道硬前置：① `validateNotAppThread()` 禁止主线程调用（而注入必须在主线程以保证时序，直接抛 `RuntimeException`）；② 需要 `signature|privileged` 级的 `INJECT_EVENTS` 权限，本应用 Manifest 未声明、也无无障碍服务，普通应用永远拿不到。因此该通道**必然降级**，保留代码只为兼容极少数有权限的场景。
- **物理属性**：压力按阶段 0.86→0.97→0.93→0.88 带 ±0.03 抖动，不再恒定 1.00；接触面积与压力正相关；`toolMajor/Minor` 30~46px 长短轴有差异；抬指压力 0、面积收缩。
- **验证手段**：`PuzzleSwipe.watchAutoSwipe` / `reportAutoSwipe` 复用 `JS_WATCH`/`JS_TAIL`，拖动后把页面侧 `isTrusted`/`force`/`radiusX/Y`/帧间隔打进日志。日志里 `trusted=1` 说明真手指注入生效，`trusted=0` 说明走了 DIRECT。
- **回退**：改造前方案备份在 `customizations/backup/`，回退步骤见该目录 `README.md`。
- 本地无 Gradle，Java 语法用最小桩 `javac` 校验（`.polydev/stub/` 仅本地验证用，不要提交）。

## 无纸阅读改造
- `customizations/forestread/ForestRead.kt` 整文件覆盖上游，移植自 Sesame-M 的 `ReadForestTask`：
  - 每章只 `sleep 400~1200ms`，上报的阅读时长随机 333~1000s（服务端按时长结算），整轮上百章几分钟读完；
  - 多本连读直到 `current >= total`；每 5 章查一次进度，剩余 ≤8g 时每章查；连续 6 章无增益/无数据则换书；
  - 单轮预算 8 分钟（受常驻任务唤醒锁 10 分钟约束），超预算 `defer` 2 分钟后继续；
  - 读满写 `FLAG_ANTFOREST_READ_DONE` 并把次数存 `forest_read_state.doneCount`，日志「本日已执行无纸化阅读 N 次，已达上限」；
  - 再次运行命中该标记 → 日志「…已达上限，跳过执行」并直接返回，不再重复阅读。
- 已废弃：上游「每章真实等 30s + 逐章 defer 续接」的旧实现，以及曾短暂加过的 `BaseModel.forestReadInterval` 字段。

## 其他自定义
- 验证延迟：BaseModel.captchaVerifyDelayMin/Max（0~10000ms，默认 1000/7000），每次识别到验证时在区间内随机取值。
- 后台保活：stayAwake 默认改 true；SmartSchedulerManager 在保持唤醒开启时等待期间也持 WakeLock（对齐旧版 main 行为）。

## 参考资料仓库：aw1y2z/Sesame-M
- 本地路径 `/workspace/sesame-m`。芝麻粒家族 **Java 版**分支（257 Java 文件，包名 `io.github.aw1y2z.sesame`），同样是 libxposed 102，自带 `util/compat/` 兼容层与 `CaptchaHook`、`SimplePageManager` 等（与 AG dev 迁移的那批文件同源）。
- 架构是**旧版 main 风格**（`execHandler` + 常驻 Service），因此「保持唤醒」默认 true 且 WakeLock **acquire 后不放** —— 这正是旧版能后台执行的原因。
- `ReadForestTask.java` 是无纸阅读的成熟实现，关键手法：每章真实只需 sleep `400~1200ms`，但上报的阅读时长是**随机 333~1000 秒**，服务端按上报时长结算；多本连读、每 5 章查进度、达限写 `Forest::readForest` 标记后跳过。比 AG dev 的「真实等 30s/章」快一个数量级，可作为移植参考。

## 验证方式
- fork `zhiyu0215/Sesame-AG` 的 Actions：`Sesame-AG 自动构建（dev 每小时跟进）` 每小时查上游 dev，有更新才构建并应用补丁。
- 本地不跑 Gradle 构建（用户偏好）；编译验证交给 GitHub Actions，报错日志回传后迭代。
- **触发构建后不必轮询等待结果**：触发成功（HTTP 204）即可结束回复，用户自行到 Actions 页面查看成败，失败后再回传日志。
- 触发方式：`POST /repos/zhiyu0215/Sesame-AG/actions/workflows/build-sesame-ag.yml/dispatches`，body `{"ref":"dev"}`；返回 422 提示无 `workflow_dispatch` 通常是 YAML 被改坏（GitHub 视该工作流为无效）。
