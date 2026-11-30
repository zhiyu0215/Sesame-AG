# Sesame-AG（fork 定制版）

> 本仓库 fork `zhiyu0215/Sesame-AG` dev 分支。所有自定义改动均以 `customizations/` 构建时补丁维护（避免被上游 `git merge -X theirs` 覆盖），并通过 GitHub Actions 自动构建。

---

## 📝 定制化更新日志

### 2026-11-30｜1. 验证码自动验证迁移（构建时补丁）
- **提交**: `9027fde4f` / `241dd6d37`
- **内容**:
  - 新增 libxposed 兼容层（`XC_MethodHook` / `XposedHelpers` / `XpCompatEngine`）
  - 迁移 21 个验证码 Java 文件 + `FeatureFlagStore.kt`
  - `apply.sh` 增加补丁应用逻辑（锚点失效时显式失败）
  - 补全 `ApplicationHook` 静态访问器（`getContext`/`getProcessName`/`getClassLoader`），修复 `PuzzleCaptchaHook.java` 编译失败
- **涉及文件**: `customizations/apply.sh`、`customizations/captcha/hook/*`（21 个 Java 文件）、`customizations/captcha/util/FeatureFlagStore.kt`

### 2026-11-30｜2. 验证延迟控制（降低风控）
- **提交**: `faf10ed6e`
- **内容**:
  - `BaseModel` 新增 `captchaVerifyDelay`（0~5000ms，默认 800）可输入字段
  - `FeatureFlagStore.getCaptchaVerifyDelay` 读取并钳制到 0~5000
  - 拼图路径（`PuzzleCaptchaSolver`）与老滑块路径（`BaseCaptchaHandler`）在识别到验证后延迟再执行
- **后续演进**: 改为 `captchaVerifyDelayMin` / `captchaVerifyDelayMax` 两个字段，每次在区间内随机取值（0~10000ms，默认 1000~7000）
- **涉及文件**: `customizations/apply.sh`（BaseModel 补丁）、`customizations/captcha/util/FeatureFlagStore.kt`、`customizations/captcha/hook/PuzzleCaptchaSolver.java`、`customizations/captcha/hook/BaseCaptchaHandler.java`

### 2026-11-30｜3. 恢复后台执行保活
- **提交**: `383f86f0c`
- **内容**:
  - `stayAwake` 默认值 `false -> true`（对齐 main 行为）
  - `SmartSchedulerManager` 保持唤醒开启时，等待期间也持 `WakeLock`
  - 修复切后台进程冻结导致任务/日志停滞的问题
- **涉及文件**: `customizations/apply.sh`（BaseModel 补丁 + SmartSchedulerManager 补丁）

### 2026-11-30｜4. 无纸阅读：单次读满上限 + 达限跳过
- **提交**: `9a58e361b`
- **内容**:
  - `ForestRead.run` 改为循环读满服务端上限
  - 读满后写入 `FLAG_ANTFOREST_READ_DONE` 并记录已达上限
  - 后续运行识别标记后跳过执行，不再重复阅读
- **涉及文件**: `customizations/forestread/ForestRead.kt`、`customizations/apply.sh`（BaseModel 补丁）

### 2026-11-30｜5. 无纸阅读：改用 Sesame-M 方案重写
- **提交**: `29952e918`
- **内容**:
  - 逐章仅等 400~1200ms，上报阅读时长随机 333~1000s，整轮几分钟读完
  - 多本连读直到服务端当日上限，每 5 章查进度（临近满额每章查）
  - 读满写 `FLAG_ANTFOREST_READ_DONE` 并记录次数，后续运行识别后跳过
  - 单轮预算 8 分钟，超出 `defer` 2 分钟后继续
  - 移除 `BaseModel.forestReadInterval` 每章间隔字段
- **涉及文件**: `customizations/forestread/ForestRead.kt`（整文件重写）、`customizations/apply.sh`（移除 forestReadInterval 字段）

### 2026-11-30｜6. 风控日志（技术排障-风控日志）
- **提交**: `c38e123f9` / `f9a693659`
- **内容**:
  - 新增 `LogChannel.RISK_CONTROL`（技术排障-风控日志，不掺入全部日志）
  - `RiskControlMonitor` 归档「模块/功能/调用」三级定位，输出格式：
    ```
    ⛔ 风控命中｜类型=限流(人气太旺啦)｜模块=会员｜功能=…｜调用=AntMemberYebExpGoldWorkflow.query｜接口=…｜码=1009｜详情=人气太旺啦
    ```
  - `RpcOfflineRisk` 命中 1009 / 人气太旺 / 验证关键词时上报
  - 拼图与滑块验证识别时上报（含触发来源）
  - 新增 `RequestManager` 入口：覆盖余额宝/提现/游戏中心等不走 `checkRes` 的 RPC
  - 业务日志正文命中限流关键词时兜底补记（30s 节流）
- **涉及文件**: `customizations/risk/RiskControlMonitor.kt`、`customizations/apply.sh`（LogCatalog/Log/RpcOfflineRisk/RequestManager 补丁）、`customizations/captcha/hook/PuzzleCaptchaSolver.java`、`customizations/captcha/hook/BaseCaptchaHandler.java`

### 2026-11-30｜7. README 精简与构建约定
- **提交**: `ebe551df2` / `901fa1365` / 本次
- **内容**:
  - 删除 README 全部上游内容，仅保留「定制化更新日志」与验证方式
  - 每条构建更新注明日期、提交号、更新内容与涉及文件
  - AGENTS.md 新增「构建更新约定」：每次提交构建须在 README 日志中追加一条（注明日期与提交号）
- **涉及文件**: `README.md`、`AGENTS.md`

### 2026-11-30｜8. 蚂蚁森林受限检测（移植 GR v2.0.1 第6条）
- **提交**: `d97839752`
- **内容**:
  - 新增 `FOREST_RESTRICT_NOTICE`（"暂时无法使用蚂蚁森林"）、`FOREST_RESTRICT_FLAG`（"AntForest::restricted"）、`FOREST_RESTRICT_TIP_KEY` 常量
  - `forestRestrictTip()`：获取缓存的受限提示原文（含服务端天数）
  - `isForestRestricted()`：当天是否已出现受限（基于 `Status.hasFlagToday`）
  - `checkForestRestrict(resultDesc)`：从收取/浇水返回文案中识别受限，打当天标记，当天只提示一次
  - `collectWater` / `collectReturnEnergy` / `collectEnergyBomb` / `waterFriends`：在收取/浇水前检查 `isForestRestricted()`，受限后跳过并记录「蚂蚁森林🚫…」日志
  - `processCollectResult`：在 `ResChecker.checkRes` 失败后调用 `checkForestRestrict(resultDesc)`，识别「请X天后再试」
- **说明**: 第5条（拼图验证完整图对比+成功位置统计）已在 `PuzzleHistory.java` 中存在，与 GR v2.0.1 同版，无需重复移植。
- **涉及文件**: `customizations/apply.sh`（AntForest.kt 补丁）

---

## 验证方式

- fork `zhiyu0215/Sesame-AG` 的 Actions：`Sesame-AG 自动构建（dev 每小时跟进）` 每小时查上游 dev，有更新才构建并应用补丁。
- 本地不跑 Gradle 构建（用户偏好）；编译验证交给 GitHub Actions，报错日志回传后迭代。
