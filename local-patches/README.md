# local-patches —— 我们对上游的修改

这个目录保存本仓库相对上游 `Sesame-AG/Sesame-AG`（分支 `dev`）的**全部自定义修改**，以 git 补丁形式存放。

## 为什么用补丁而不是直接改文件

上游更新频繁，直接改文件会在下次同步时被覆盖或产生大量冲突。补丁只描述"我们改了什么"，
因此可以在上游最新代码上重放，既拿到上游的新功能，又保留我们的修改。
`.github/workflows/upstream-build.yml` 就是按这个思路工作的：拉上游最新代码 → 应用本目录的补丁 → 编译签名。

## 文件

| 文件 | 内容 |
| --- | --- |
| `0001-captcha-and-risk-center.patch` | 自动验证（滑块/拼图验证码）迁移 + 风控中心 + 1009 业务限流跳过 |

## 补丁覆盖的改动

- 新增 `hook/captcha/` 共 18 个文件：从 `Dragon813/Sesame-GR` 迁移的验证码自动处理，已全部 Kotlin 化并适配 libxposed 102。
- 新增 `util/RiskReport.kt`、`util/RiskSkipStore.kt`、`util/TaskScope.kt`、`util/TaskRiskTrace.kt`：风控中心的结构化日志、按日跳过列表、任务上下文定位。
- 修改 `LogCatalog`/`Log`（新增"风控中心"通道）、`RpcOfflineRisk`（`classify()` 区分硬拦截与业务限流）、`ResChecker`（豁免判定提前）、`BaseModel`/`CustomSettings`（开关 + 功能多选）、`TaskFlow`/`TaskRunner`（业务限流改为跳过并记入今日列表）、`StoreAccess`/`Files`（二进制写入）、`ApplicationHook`（安装验证码 Hook）。

## 如何更新补丁

在本仓库工作区改完代码后，重新导出（会覆盖旧补丁）。注意补丁必须相对**上游**生成——提交过自己的修改后，HEAD 已不再是上游，直接 `git diff` 只会得到增量。

```bash
cd sesame-ag
git remote add upstream https://github.com/Sesame-AG/Sesame-AG.git   # 只需一次
git fetch upstream dev
BASE=$(git merge-base upstream/dev HEAD)                              # 上游基点，即分叉处
git add -A
git diff --cached --binary "$BASE" -- . ':(exclude)local-patches' ':(exclude).github' \
  > local-patches/0001-captcha-and-risk-center.patch
git reset
```

> 必须排除 `local-patches`（否则补丁会把自己包进去）和 `.github`（CI 配置属于本仓库，不该重放到上游代码里）。
> 导出后确认文件数正常（当前 33 个）：`grep -c '^diff --git' local-patches/0001-captcha-and-risk-center.patch`。
> 如果这个数明显偏小，说明 `BASE` 取错了（拿到的是自己的提交而不是上游）。

新增一组互相独立的改动时，建议用新编号文件（如 `0002-xxx.patch`），便于单独回退。

## 验证补丁能否应用

```bash
git clone --depth 1 --branch dev https://github.com/Sesame-AG/Sesame-AG.git /tmp/up
cd /tmp/up
git apply --check /path/to/sesame-ag/local-patches/*.patch
```

`--check` 通过即表示能干净应用；若报冲突，说明上游改动碰到了同一段代码，需要先在本仓库合并上游、重新导出补丁。
