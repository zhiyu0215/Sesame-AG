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

## 滑块/拼图验证的触摸注入（A+B 方案）
- 派发统一走 `customizations/captcha/hook/TouchInjector.java`，**不要再直接 `view.dispatchTouchEvent`**：
  - 优先 `Instrumentation.sendPointerSync`（系统输入管线，页面侧 `isTrusted=true`）；本进程内失败一次即 `markInstrumentationBroken` 永久降级 DIRECT，避免每次验证都白试。
  - `sendPointerSync` 必须在主线程调用（内部会等待事件被消费），非主线程直接返回 false 走降级。
- **坐标语义**：`TouchInjector.send` 统一收**屏幕绝对坐标**（系统管线要求）；降级 DIRECT 时由 `send` 内部 `offsetLocation` 换算回视图内坐标，调用方**不要再减 `origin`**。`PuzzleCaptchaHook.swipeView` 原本算的是视图内坐标，已先 `getLocationOnScreen` 换算成屏幕坐标再传入。
- **排查要点**：`PuzzleSwipe.finish` 会打印「拖动结束：已递交/未递交（原因，方式=…）」，任何中止（`WINDOW_UNAVAILABLE`/`DOWN_REJECTED`/`CANCELLED`）都会留痕；`begin` 的日志带「窗口就绪=」。若这两条都没有，说明 `PuzzleSwipe.start` 根本没被调用，问题在识别阶段（`PuzzleCaptchaSolver` 的「第N次识别成功，开始拖动」）而非注入层。
- **「滑块验证方式」条目**：风控日志里「⚠️ 风控命中 | 滑块/拼图验证」之后紧跟一条 `🖐️ 滑块验证方式 | 模拟真手指滑动（系统级注入）/旧方案直接派发 | 结果=✅成功/❌失败 | 模块/功能 | 原因 | 详情`。由 `RiskLog.recordSwipeMode(...)` 写入，数据来自 `PuzzleSwipe.takeReport()`（`SwipeReport.realFinger` 取 `TouchInjector.preferredChannel()==INSTRUMENTATION`）。**两处记录点必须成对调用**：`showResultToast`（验证弹窗）与 `reportManualForPage`（页面自带拼图），`takeReport()` 会清空，避免重复。日志文案一律中文，不要再往风控日志里塞 `INSTRUMENTATION`/`INPUT_FINISHED` 这类英文常量。
- **物理属性**：压力按阶段 0.86→0.97→0.93→0.88 带 ±0.03 抖动，不再恒定 1.00；接触面积与压力正相关；`toolMajor/Minor` 30~46px 长短轴有差异；抬指压力 0、面积收缩。
- **验证手段**：`PuzzleSwipe.watchAutoSwipe` / `reportAutoSwipe` 复用 `JS_WATCH`/`JS_TAIL`，拖动后把页面侧 `isTrusted`/`force`/`radiusX/Y`/帧间隔打进日志。日志里 `trusted=1` 说明系统级注入生效，`trusted=0` 说明已降级为 DIRECT。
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
