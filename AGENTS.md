# AGENTS.md

## 项目现状
- `dev` 分支已整体迁移到 **libxposed API 102**（禁止调用 `de.robv.android.xposed`）。
- 包名：`io.github.aoguai.sesameag`。

## 验证码迁移（自动验证/滑动/拼图）
- 以 `customizations/` 补丁方式维护：`customizations/apply.sh` 在 GitHub Actions 构建前应用。
- 原因：`build-sesame-ag.yml` 用 `git merge upstream/dev -X theirs` 同步上游，源码树的直接改动会在冲突时被上游覆盖，因此迁移只能走构建时补丁。
- 补丁分两类：新增文件放 `customizations/captcha/`（cp 落盘）；修改型文件（Log/Toast/TimeUtil/BaseModel/ApplicationHook/SmartSchedulerManager）在 apply.sh 内用锚点替换，锚点失效会显式报错。

## 无纸阅读改造
- `customizations/forestread/ForestRead.kt` 整文件覆盖上游：每章间隔可配（BaseModel.forestReadInterval，5~20s 默认 10s）、单次运行循环读满服务端上限、读满后写 `FLAG_ANTFOREST_READ_DONE` 并记录「已达上限」，后续运行识别该标记直接跳过。

## 其他自定义
- 验证延迟：BaseModel.captchaVerifyDelayMin/Max（0~10000ms，默认 1000/7000），每次识别到验证时在区间内随机取值。
- 后台保活：stayAwake 默认改 true；SmartSchedulerManager 在保持唤醒开启时等待期间也持 WakeLock（对齐旧版 main 行为）。

## 验证方式
- fork `zhiyu0215/Sesame-AG` 的 Actions：`Sesame-AG 自动构建（dev 每小时跟进）` 每小时查上游 dev，有更新才构建并应用补丁。
- 本地不跑 Gradle 构建（用户偏好）；编译验证交给 GitHub Actions，报错日志回传后迭代。
