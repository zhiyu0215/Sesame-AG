# AGENTS.md

## 项目现状
- `dev` 分支已整体迁移到 **libxposed API 102**（禁止调用 `de.robv.android.xposed`）。
- 包名：`io.github.aoguai.sesameag`。

## 验证码迁移（自动验证/滑动/拼图）
- 以 `customizations/` 补丁方式维护：`customizations/apply.sh` 在 GitHub Actions 构建前应用。
- 原因：`build-sesame-ag.yml` 用 `git merge upstream/dev -X theirs` 同步上游，源码树的直接改动会在冲突时被上游覆盖，因此迁移只能走构建时补丁。
- 补丁分两类：新增文件放 `customizations/captcha/`（cp 落盘）；修改型文件（Log/Toast/TimeUtil/BaseModel/ApplicationHook/SmartSchedulerManager）在 apply.sh 内用锚点替换，锚点失效会显式报错。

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

## 蚂蚁森林受限检测（移植 GR v2.0.1 第6条）
- 目的：检测「您暂时无法使用蚂蚁森林，请X天后再试」，出现后当天不再浇水和收取能量，避免连续无效请求。
- 实现（`customizations/apply.sh` 对 `AntForest.kt` 做锚点补丁）：
  - 常量：`FOREST_RESTRICT_NOTICE="暂时无法使用蚂蚁森林"`、`FOREST_RESTRICT_FLAG="AntForest::restricted"`、`FOREST_RESTRICT_TIP_KEY="ForestRestrictTip"`
  - `forestRestrictTip()`：从 `RuntimeInfo` 读取缓存的服务端原文（含天数）
  - `isForestRestricted()`：基于 `Status.hasFlagToday("AntForest::restricted")` 判断当天是否已受限
  - `checkForestRestrict(resultDesc)`：从返回文案识别受限，打当天标记，当天只提示一次
  - 插入点：`collectWater`、`collectReturnEnergy`、`collectEnergyBomb`、`waterFriends` 在收取/浇水前检查 `isForestRestricted()`，受限后跳过并记录日志；`processCollectResult` 在 `ResChecker.checkRes` 失败后调用 `checkForestRestrict(resultDesc)`
- 第5条（拼图验证完整图对比+成功位置统计）已在 `customizations/captcha/hook/PuzzleHistory.java` 中存在，与 GR v2.0.1 同版，无需重复移植。

## 风控日志（日志中心-技术排障-风控日志）
- 新增通道 `LogChannel.RISK_CONTROL`（loggerName `risk_control`，`mirrorToRecord=false`，不进「全部日志」），日志中心按 `LogCatalog.viewerSections()` 动态渲染，无需改 UI。
- `customizations/risk/RiskControlMonitor.kt`（复制到 util/）负责归档：输出格式 `⛔ 风控命中｜类型=…｜模块=…｜功能=…｜调用=…｜接口=…｜码=…｜详情=…`。
  - 三级定位（粒度由粗到细）：**模块**＝RPC 来源在 `LogCatalog` 别名表反查，查不到回落「最近一次业务日志所属模块」；**功能**＝最近一步业务日志的可读文案（如「游戏中心🎮[赚现金提现]…」）；**调用**＝调用栈回溯到的业务代码位置（类.方法，如 `AntMemberYebExpGoldWorkflow.query`）；**接口**＝触发风控的具体 RPC 方法名。
  - 「最近一次业务活动」由 `Log.write()` 调用 `noteActivity()` 采集（LOG/RISK/CAPTURE 通道跳过，防自我覆盖）。
- 上报入口（apply.sh 锚点补丁）：
  1. `RpcOfflineRisk.enterOfflineIfNeeded`：所有 checkRes 风控响应都会经过，`code=1009`/含「人气太旺」→ 限流类；含验证关键词 → 验证码类。
  2. `RequestManager.kt`：**所有**经 RequestManager 的 RPC（含余额宝/提现/游戏中心等不走 checkRes 的接口）命中风控/验证时留痕，并带具体方法与调用位置。
  3. `PuzzleCaptchaSolver.analyze`（识别到拼图滑块时）＋ `currentSource` 字段（验证弹窗/XRiver页面/H5风险页）。
  4. `BaseCaptchaHandler`（发现「向右滑动验证/拖动滑块」文本时）。
- 兜底：业务日志正文直接命中限流关键词时，`noteActivity` 会补记一条（同文案 30s 节流）。
- 改源码 + 跑 apply.sh 前**必须先 `git restore app/src/main/java/`**，否则 stayAwake 等一次性锚点会因已替换而报「锚点未找到」。

## 参考资料仓库：aw1y2z/Sesame-M
- 本地路径 `/workspace/sesame-m`。芝麻粒家族 **Java 版**分支（257 Java 文件，包名 `io.github.aw1y2z.sesame`），同样是 libxposed 102，自带 `util/compat/` 兼容层与 `CaptchaHook`、`SimplePageManager` 等（与 AG dev 迁移的那批文件同源）。
- 架构是**旧版 main 风格**（`execHandler` + 常驻 Service），因此「保持唤醒」默认 true 且 WakeLock **acquire 后不放** —— 这正是旧版能后台执行的原因。
- `ReadForestTask.java` 是无纸阅读的成熟实现，关键手法：每章真实只需 sleep `400~1200ms`，但上报的阅读时长是**随机 333~1000 秒**，服务端按上报时长结算；多本连读、每 5 章查进度、达限写 `Forest::readForest` 标记后跳过。比 AG dev 的「真实等 30s/章」快一个数量级，可作为移植参考。

## 构建更新约定（每次提交构建必须遵守）
- 每次构建更新（功能/修复/文档改动）提交时，**必须在 `README.md` 的「定制化更新日志」中追加一条**，注明：日期、提交号、更新内容（含涉及的 `customizations/` 文件）。
- 提交信息（commit message）须写明本次更新的具体内容与目的，便于回溯。
- 文档类改动（如 README 本身）同样记录，但无需触发构建。

## 验证方式
- fork `zhiyu0215/Sesame-AG` 的 Actions：`Sesame-AG 自动构建（dev 每小时跟进）` 每小时查上游 dev，有更新才构建并应用补丁。
- 本地不跑 Gradle 构建（用户偏好）；编译验证交给 GitHub Actions，报错日志回传后迭代。
