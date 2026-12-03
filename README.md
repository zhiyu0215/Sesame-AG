# 芝麻粒 AG DEV · 构建更新记录

> 本文件仅记录本仓库每次构建的核心更新内容，按时间**倒序**排列。
> 上游源码说明、安装与使用文档请参见上游仓库。

当前基线版本：`v0.2.8`　｜　分支：`dev`　｜　构建方式：GitHub Actions 自动构建

---

## 2026-12-02

### `v0.2.8-20261202-root-swipe-bindfix` · 修复 root 通道首次绑定必失败、日志无输出

- **根因**：`bindService` 的 `ServiceConnection` 回调是异步投递到主线程的，而 `RootSwipe.available()` 发起绑定后**立即**读 `sService`，首次调用必然拿到 null → 判定旧方案，且 `usedRoot` 定型后不再重试
- **修复**：新增 `RootTouchBridge.waitBound(timeout)`，绑定后短间隔轮询等待（最多 1.2 秒），首次验证即可用上 root 通道
- **补全诊断日志**：绑定全流程留痕——「开始绑定 root/Shizuku 命令通道」「已连接」「通道未连接：<原因>」，此前只在失败分支才打日志，成功或进行中静默，导致搜不到 `RootTouchBridge`
- **提前失败原因**：`Context` 为空、非主线程绑定都改为显式记录，不再静默返回 false

### `v0.2.8-20261202-root-swipe` · 滑块验证改走 root/Shizuku 真手指注入

- **根因确认**：`Instrumentation.sendPointerSync` 需 `INJECT_EVENTS`（`signature|privileged`，普通应用拿不到）且禁止主线程调用，因此必然降级。原「系统级注入」方案不可行，移除该路径的优先地位
- **新增 root/Shizuku 通道**：`RootTouchBridge`（hook 进程内绑定 `ICommandService`，`enforceTrustedCaller` 已允许目标应用 uid）+ `RootSwipe`（把轨迹转成 `input` 命令交给 `SafeRootShell`/`ShizukuShell` 执行），事件由系统注入，页面侧 `isTrusted=true`
- **注入顺序**：`input swipe`（单进程内 DOWN→MOVE→UP，`downTime` 一致、手势完整）优先；失败回退逐帧 `input motionevent`（保留曲线轨迹，但每条命令 `downTime` 独立，可能被 InputManager 当作不同手势）；两者都不可用才回退旧方案直接派发
- **日志体现通道**：`🖐️ 滑块验证方式 | 模拟真手指滑动（root/Shizuku shell 注入）/ 旧方案直接派发`，详情里追加「通道=root/Shizuku shell 注入」与轨迹帧数、计划时长

### `v0.2.8-20261202-swipe-mode-log` · 风控日志新增「滑块验证方式」条目

- **新增风控日志条目**：`RiskLog.recordSwipeMode(...)` 紧接「风控命中 | 滑块/拼图验证」之后输出一条，中文直读：`🖐️ 滑块验证方式 | 模拟真手指滑动 / 旧方案直接派发（非真手指） | 结果=✅ 滑动成功 / ❌ 滑动失败 | 模块=… | 功能=… | 原因=… | 详情=轨迹帧数…`
- **结果回传**：`PuzzleSwipe` 新增 `SwipeReport`（`realFinger`/`delivered`/`reason`/`detail`）与 `takeReport()`，`finish()` 时写入，`PuzzleCaptchaHook` 在两条滑块记录点（`showResultToast`、`reportManualForPage`）紧随命中条目写入并清空
- **日志中文化**：`PuzzleSwipe` 的「开始拖动」「拖动结束」不再出现 `INSTRUMENTATION`/`DIRECT`/`INPUT_FINISHED` 等英文常量，改为「模拟真手指（系统级注入）/旧方案直接派发」「滑动轨迹已完整递交」等中文描述；`TouchInjector.describe()` 同步中文化

### `v0.2.8-20261202-touch-fix` · 修复注入层静默中止与降级坐标偏移

- **修复静默中止**：`PuzzleSwipe.begin` 原先在 `windowReady` 为 false 时直接 `return` 且不留日志，导致滑块验证既不拖动也无任何输出。现改为不中止（交给 `send` 自动降级），并在日志中带出「窗口就绪=」
- **修复降级坐标偏移**：`TouchInjector.send` 降级 DIRECT 时用屏幕坐标调 `dispatchTouchEvent`（该 API 要视图内坐标），整条轨迹偏移一个窗口位置。现由 `send` 内部 `offsetLocation` 换算
- **修复兜底坐标来源**：`PuzzleCaptchaHook.swipeView` 算的是视图内坐标，已先 `getLocationOnScreen` 换算为屏幕坐标再传入
- **可观测性**：`PuzzleSwipe.finish` 打印「拖动结束：已递交/未递交（原因）」，`WINDOW_UNAVAILABLE`/`DOWN_REJECTED`/`CANCELLED` 等中止路径全部留痕

### `v0.2.8-20261202-touch-injection` · 滑块验证改为系统级注入 + 真手指物理属性

- **A 系统级注入**：新增 `TouchInjector`，优先走 `Instrumentation.sendPointerSync`，事件真正进入系统输入管线（InputManager → Window → View），页面侧 `isTrusted` 为 true；注入失败则本进程内永久降级为 `dispatchTouchEvent`，不反复白试
- **B 物理属性拟真**：压力不再恒定 1.00，按阶段 0.86→0.97→0.93→0.88 并带抖动；接触面积与压力正相关；`toolMajor/Minor` 30~46px 长短轴有差异；抬指压力归零、面积收缩；`toolType` 显式 FINGER
- **坐标语义修正**：`PuzzleSwipe.send` 由视图内坐标改为屏幕绝对坐标（系统管线要求），DOWN/MOVE/UP/CANCEL 四处同步
- **兜底同步**：`MotionEventSimulator` 也改走 `TouchInjector`，不再用 `pressure=1f/size=1f`
- **可验证**：复用既有 `JS_WATCH`/`JS_TAIL`，拖动后回读页面侧 `isTrusted`/`force`/`radius`/帧间隔写日志，直接确认注入是否生效
- **已备份**：改造前方案存于 `customizations/backup/`，附回退步骤

### `v0.2.8-20261202-risklog-attribution` · 修复风控日志漏记与归属未知

- **修复「人气太旺啦」从不命中**：上游 `RpcOfflineRisk.isAdTrafficRisk` 只比对同一对象的 `retCode==217 && sspErrorCode==61002`，而真实响应里风控码常落在 `code`/`resultCode`/`errorCode` 并嵌在 `resData` 中，导致判定恒为 false、`AntOrchard`/`AntStall` 的 `RiskLog.record(AD_TRAFFIC)` 永不触发。改为按 `extractCode` 字段集合递归匹配（217 或 61002 任一命中即算），并纳入 `_taskFlowStopObject`
- **修复模块/功能显示「未知」**：验证码与风控回调由目标应用主线程触发，与任务线程不共享 ThreadLocal，`currentContext()` 只读线程栈必然为空。`RiskLog` 新增 `@Volatile fallbackContext`（`enterFlow` 时刷新、close 时刻意保留），`currentContext()` 先取线程栈再回退到它
- **补丁化**：`RpcOfflineRisk.kt` 为上游文件，新增幂等补丁（marker `matchesAdTrafficCode`），避免上游同步后修复丢失

### `v0.2.8-20261202-concise-notes` · 构建说明精简为核心条目

- **统一精简格式**：新增 `customizations/ci/format_changes.py`，Release 说明与步骤摘要共用：去哈希、去 `[skip ci]`、过滤 `merge`/`chore`/`ci`/`docs`/`style`/`test` 等杂项、去重、单条超 72 字截断、最多 12 条并追加「… 等共 N 项」
- **上游同步同样体现**：「📥 上游同步更新」不再输出 `git log --oneline` 原始内容（含哈希与 merge），改为与自有改动一致的精简条目
- **构建信息压缩**：原「原仓库 dev 分支最新提交」三行合并为一行「上游基线」
- **兜底文案**：无有效条目时显示「本次仅同步上游代码，无自定义改动」/「仅构建流程 / 杂项改动」，不再出现空段落

### `v0.2.8-20261202-release-notes` · 构建说明只显示本次变更

- **Release 说明改为「本次构建新增 / 修复」**：由 CI 从「上一个 Release 标签 → 本次 HEAD」的提交自动生成，并排除上游同步来的提交，只体现本次构建自己的新增与修复
- **移除累积清单**：删除 `customizations/build-highlights.md`，不再每次全量追加历史功能，避免 Release 说明越滚越长、看不出本次改了什么
- **无需人工维护**：提交信息即构建说明来源，写清 `<type>(<scope>): 说明` 即可自动呈现

### `v0.2.8-20261202-risklog-fix` · 修复构建失败

- **修复编译失败**：`apply.sh` 的 `Log.kt`/`Toast.kt`/`TimeUtil.kt` 补丁未做幂等，在已打补丁的源码上重复应用，导致 `@JvmStatic`/`@JvmOverloads` 重复（`This annotation is not repeatable`）与 `sleep` 重复定义（`Conflicting overloads`）
- **补丁全部幂等化**：7 个修改型文件统一改用 `patch_idempotent`，重复执行打印「⏭ 跳过」
- **清理源码树重复**：还原被多次应用污染的 `Log.kt`、`Toast.kt`、`TimeUtil.kt`

### `v0.2.8-20261202-risklog` · 风控日志

- **新增「日志中心-技术排障-风控日志」**：独立 `risk` 通道，与业务/错误日志分离
- **覆盖范围**：滑块/拼图验证（含自动通过）、验证弹窗提示语、页面拼图失败、“人气太旺啦”（XLight 217/61002）、访问被拒绝/需要验证等通用风控
- **精确归属**：每条记录带「模块 + 具体功能 + 来源 + 处理结果」，由任务流执行期上下文自动注入
- **补丁化**：`RiskLog.kt` 新增文件 + `apply.sh` 幂等补丁，上游同步不丢失
- **修复 `apply.sh` 不可重复执行**：全部补丁改为幂等（已应用则打印「⏭ 跳过」），重复运行不再因锚点失配中断

### `v0.2.8-20261202-fb091bd7` · 构建中

- **构建日志体现核心功能**：新增 `customizations/build-highlights.md` 维护当前版本核心自定义功能清单，Release 说明自动追加「✨ 本次构建核心重点功能」段落
- **确立构建留痕约定**：每次构建按模板在 README 补更新日志、在构建日志体现核心重点功能
- 修复 Release 说明 heredoc 缩进错误导致的 workflow 无效（`workflow_dispatch` 丢失）

### `v0.2.8-20261202-fd383e22` · 01:53 构建

**上游同步（4 项）**

| 提交 | 内容 |
|------|------|
| `94444525` | 修正物种刮卡、巡护道具与海洋领奖结果判断 |
| `7fe8b9e0` | 无纸阅读查询鉴权失效后支持重新登录 |
| `39bc0d19` | 蚂蚁庄园支持饲料兑换面包，完善任务领奖与资源消费续接 |
| `0c0d61bc` | 接入 P2E 非时长任务，补齐游戏进度与上报回执解析 |

---

## 2026-11-30　自定义改动集中提交

### 无纸阅读（`29952e91`、`9a58e361`）

- `29952e91` **用 Sesame-M 方案重写无纸阅读**
  - 每章仅 `sleep 400~1200ms`，上报阅读时长随机 `333~1000s`（服务端按上报时长结算），整轮上百章几分钟读完
  - 多本连读直到 `current >= total`
  - 每 5 章查一次进度；剩余 ≤8g 时每章查
  - 连续 6 章无增益 / 无数据则换书
  - 单轮预算 8 分钟（受常驻任务唤醒锁 10 分钟约束），超预算 `defer` 2 分钟后继续
  - 读满写 `FLAG_ANTFOREST_READ_DONE`，次数存 `forest_read_state.doneCount`；再次运行命中标记则日志提示已达上限并直接返回
- `9a58e361` 无纸阅读：单次读满上限 + 每章间隔可配 + 达限跳过

### 后台保活（`383f86f0`）

- `stayAwake` 默认改为 `true`
- `SmartSchedulerManager` 在保持唤醒开启时，等待期间同样持有 WakeLock（对齐旧版 main 行为）

### 验证延迟控制（`faf10ed6`）

- 新增 `BaseModel.captchaVerifyDelayMin / Max`（`0~10000ms`，默认 `1000 / 7000`）
- 每次识别到验证时在该区间内随机取值，降低风控命中率

### 自动验证迁移（`9027fde4`、`241dd6d3`）

- `9027fde4` 将 GR 的自动验证（滑动、拼图）迁移为**构建时补丁**，落盘至 `customizations/captcha/`
- `241dd6d3` 补全 `ApplicationHook` 静态访问器，修复编译失败

---

## 2026-11-29

### 补丁体系建立（`cb0eee0d`）

- CI 新增 `customizations/apply.sh` 自定义改动脚本

---

## 附：补丁机制说明

### 约定：每次构建都要留痕

1. **README 更新日志**：每次构建（含上游同步、自定义改动、回退）都必须在本文件按现有模板新增一条记录，格式为：

   ```
   ## YYYY-MM-DD

   ### `vX.Y.Z-YYYYMMDD-<短哈希>` · HH:MM 构建

   - 核心改动 1
   - 核心改动 2
   ```

   日期段落按时间**倒序**排列，同一天多次构建写在同一个日期段落下。只写**核心重点**，不罗列全部提交。

2. **构建说明只体现本次变更**：`build-sesame-ag.yml` 生成 Release 说明时，自动取「上一个 Release 标签 → 本次 HEAD」之间**本仓库自有**的提交（`--not upstream/dev`，排除上游同步内容），渲染为「✨ 本次构建新增 / 修复」段落。**不再维护累积功能清单**，因此提交信息要写清本次改动（`feat(scope): 说明` / `fix(scope): 说明`）。

### 铁律：自定义改动一律走 `customizations/`，禁止直接改源码

- **所有**自定义改动写入 `customizations/`，由 `apply.sh` 在构建时打补丁；**不要**直接提交 `app/src/main/java/` 下的改动。
- 原因：`build-sesame-ag.yml` 使用 `git merge upstream/dev -X theirs` 同步上游，直接修改源码会在冲突时被上游覆盖，改动会丢失。
- 教训：曾把打完补丁的源码直接提交进仓库，`sync-upstream` 还原后 `apply.sh` 再次插入，导致 `ApplicationHook` / `AntForest` 等出现**重复定义**（`Conflicting overloads`）编译失败。源码树必须保持上游原样。

### 补丁分类

| 类型 | 处理方式 | 位置 |
|------|----------|------|
| 新增文件 | 构建时 `cp` 落盘 | `customizations/captcha/`、`customizations/forestread/` |
| 修改型文件 | `apply.sh` 锚点替换 | `Log` / `Toast` / `TimeUtil` / `BaseModel` / `ApplicationHook` / `SmartSchedulerManager` |

⚠️ **注意**：修改源码后运行 `apply.sh` 前，必须先执行 `git restore app/src/main/java/`，否则一次性锚点会因已被替换而报「锚点未找到」。
