#!/bin/bash
set -e

echo "=== 应用自定义改动 ==="

# 改动1: 可执行槽位上限改为10
SLOT_FILE="app/src/main/java/io/github/aoguai/sesameag/hook/AccountSlotRegistry.kt"
if [ -f "$SLOT_FILE" ]; then
    sed -i 's/const val MAX_EXECUTABLE_ACCOUNT_SLOTS = [0-9]*/const val MAX_EXECUTABLE_ACCOUNT_SLOTS = 10/' "$SLOT_FILE"
    echo "✅ 槽位上限=10 ($SLOT_FILE)"
else
    echo "⚠️ 未找到 $SLOT_FILE，跳过"
fi

# 改动2: 复制验证码迁移模块（GR「自动验证(滑动和拼图)」迁移到 dev 的新增文件）
CAPTCHA_HOOK_SRC="customizations/captcha/hook"
CAPTCHA_UTIL_SRC="customizations/captcha/util"
HOOK_DST="app/src/main/java/io/github/aoguai/sesameag/hook"
UTIL_DST="app/src/main/java/io/github/aoguai/sesameag/util"

if [ -d "$CAPTCHA_HOOK_SRC" ]; then
    for f in "$CAPTCHA_HOOK_SRC"/*.java; do
        cp "$f" "$HOOK_DST/"
        echo "✅ 已复制 $(basename "$f") -> $HOOK_DST/"
    done
else
    echo "❌ 未找到 $CAPTCHA_HOOK_SRC，终止"
    exit 1
fi

if [ -f "$CAPTCHA_UTIL_SRC/FeatureFlagStore.kt" ]; then
    cp "$CAPTCHA_UTIL_SRC/FeatureFlagStore.kt" "$UTIL_DST/"
    echo "✅ 已复制 FeatureFlagStore.kt -> $UTIL_DST/"
else
    echo "❌ 未找到 $CAPTCHA_UTIL_SRC/FeatureFlagStore.kt，终止"
    exit 1
fi

# 改动2.5: 复制无纸阅读整文件覆盖（每章间隔可配 + 单次运行读满上限 + 达限标记跳过）
FOREST_READ_SRC="customizations/forestread/ForestRead.kt"
FOREST_READ_DST="app/src/main/java/io/github/aoguai/sesameag/task/antForest/ForestRead.kt"
if [ -f "$FOREST_READ_SRC" ]; then
    cp "$FOREST_READ_SRC" "$FOREST_READ_DST"
    echo "✅ 已复制 ForestRead.kt -> $FOREST_READ_DST"
else
    echo "❌ 未找到 $FOREST_READ_SRC，终止"
    exit 1
fi

# 改动2.6: 复制风控日志聚合器（滑块/拼图验证与「人气太旺啦」的模块/功能归档）
RISK_SRC="customizations/risk/RiskControlMonitor.kt"
if [ -f "$RISK_SRC" ]; then
    cp "$RISK_SRC" "$UTIL_DST/"
    echo "✅ 已复制 RiskControlMonitor.kt -> $UTIL_DST/"
else
    echo "❌ 未找到 $RISK_SRC，终止"
    exit 1
fi

# 改动3~7: 对 5 个「修改型」文件做精确锚点补丁（锚点缺失会显式失败，绝不静默跳过）
python3 - <<'PYEOF'
import sys

def patch(path, replacements, optional=False):
    try:
        with open(path, 'r', encoding='utf-8') as f:
            text = f.read()
    except FileNotFoundError:
        if optional:
            print(f"⚠️ 文件不存在，跳过: {path}")
            return
        print(f"❌ 文件不存在，无法打补丁: {path}", file=sys.stderr)
        sys.exit(1)
    for old, new in replacements:
        if old not in text:
            if optional:
                print(f"⚠️ 锚点已匹配或缺失，跳过: {path} ({old[:60]!r})")
                continue
            print(f"❌ 锚点未找到 in {path}: {old[:80]!r}", file=sys.stderr)
            sys.exit(1)
        text = text.replace(old, new, 1)
    with open(path, 'w', encoding='utf-8') as f:
        f.write(text)
    print(f"✅ 已应用补丁: {path}")

# ---- Log.kt：给 e / record 加 @JvmOverloads，让 Java 少参调用可编译 ----
patch('app/src/main/java/io/github/aoguai/sesameag/util/Log.kt', [
    (
        '    fun e(tag: String, msg: String, th: Throwable? = null) {',
        '    @JvmOverloads\n    fun e(tag: String, msg: String, th: Throwable? = null) {',
    ),
    (
        '    fun record(msg: String, type: Int = 1) {',
        '    @JvmOverloads\n    fun record(msg: String, type: Int = 1) {',
    ),
    (
        '    fun record(tag: String, msg: String, type: Int = 1) {',
        '    @JvmOverloads\n    fun record(tag: String, msg: String, type: Int = 1) {',
    ),
])

# ---- Toast.kt：给 show 加 @JvmStatic ----
patch('app/src/main/java/io/github/aoguai/sesameag/hook/Toast.kt', [
    (
        '    fun show(message: String?, force: Boolean = false) {',
        '    @JvmStatic\n    fun show(message: String?, force: Boolean = false) {',
    ),
])

# ---- TimeUtil.kt：新增 sleep（委托现有 sleepCompat） ----
patch('app/src/main/java/io/github/aoguai/sesameag/util/TimeUtil.kt', [
    (
        '''    @JvmStatic
    fun sleepCompat(millis: Long) {
        if (millis <= 0) return
        TaskExecutionReport.current()?.recordActivity(millis)
        java.util.concurrent.locks.LockSupport.parkNanos(millis * NANOS_PER_MILLISECOND)
    }''',
        '''    @JvmStatic
    fun sleepCompat(millis: Long) {
        if (millis <= 0) return
        TaskExecutionReport.current()?.recordActivity(millis)
        java.util.concurrent.locks.LockSupport.parkNanos(millis * NANOS_PER_MILLISECOND)
    }

    @JvmStatic
    fun sleep(millis: Long) {
        sleepCompat(millis)
    }''',
    ),
])

# ---- BaseModel.kt：新增 autoSlideCaptchaEnabled 字段并注册 ----
patch('app/src/main/java/io/github/aoguai/sesameag/model/BaseModel.kt', [
    (
        '        modelFields.addField(sendHookDataUrl) // Hook数据转发地址',
        '        modelFields.addField(sendHookDataUrl) // Hook数据转发地址\n        modelFields.addField(autoSlideCaptchaEnabled) // 自动验证(滑动和拼图)\n        modelFields.addField(captchaVerifyDelayMin) // 自动验证延迟最小值(毫秒)\n        modelFields.addField(captchaVerifyDelayMax) // 自动验证延迟最大值(毫秒)',
    ),
    (
        '        val stayAwake: BooleanModelField =',
        '''        /**
         * 自动验证(滑动和拼图)
         */
        val autoSlideCaptchaEnabled: BooleanModelField =
            BooleanModelField("autoSlideCaptchaEnabled", "自动验证(滑动和拼图)", true)

        /**
         * 自动验证延迟：识别到需要验证后，在 [最小值, 最大值] 区间内随机等待，0~10000。
         */
        val captchaVerifyDelayMin: IntegerModelField =
            IntegerModelField("captchaVerifyDelayMin", "验证延迟最小值(毫秒)", 1000, 0, 10000)

        val captchaVerifyDelayMax: IntegerModelField =
            IntegerModelField("captchaVerifyDelayMax", "验证延迟最大值(毫秒)", 7000, 0, 10000)

        val stayAwake: BooleanModelField =''',
    ),
], optional=True)

# ---- SmartSchedulerManager.kt：保持唤醒开启时，等待期间也持锁，避免后台进程被冻结 ----
patch('app/src/main/java/io/github/aoguai/sesameag/hook/keepalive/SmartSchedulerManager.kt', [
    (
        '''                // 公共定时器等待调用方指定的触发间隔，保留到点执行语义；不是额外业务限速。
                delay(finalDelay)''',
        '''                // 公共定时器等待调用方指定的触发间隔，保留到点执行语义；不是额外业务限速。
                // 保持唤醒开启时，等待期间也持锁，避免后台进程被冻结导致计时停滞。
                if (BaseModel.stayAwake.value == true) {
                    executionWakeLock = acquireWakeLock(finalDelay + 5000)
                }
                delay(finalDelay)''',
    ),
    (
        '''                if (isActive) {
                    Log.record(TAG, "▶️ 开始执行: [$taskName] | ID:$taskId")
                    executionWakeLock = if (BaseModel.stayAwake.value == true) {
                        acquireWakeLock(PersistentScheduleDefaults.DEFAULT_EXECUTION_WAKELOCK_MS)
                    } else {
                        null
                    }
                    // 调度回调不触碰 UI，保持在后台调度执行，避免占用宿主主线程造成 ANR。''',
        '''                if (isActive) {
                    Log.record(TAG, "▶️ 开始执行: [$taskName] | ID:$taskId")
                    // 调度回调不触碰 UI，保持在后台调度执行，避免占用宿主主线程造成 ANR。''',
    ),
], optional=True)

# ---- ApplicationHook.kt：import + 常量 + 暴露 XposedInterface + 安装方法 + 调用 ----
feature_hooks_block = '''    // --- 验证码/滑块 Hook 安装 ---
    private fun scheduleFeatureHooks() {
        if (!featureHooksScheduled.compareAndSet(false, true)) {
            return
        }
        execute(Runnable {
            try {
                installFeatureHooks()
            } finally {
                featureHooksScheduled.set(false)
            }
        })
    }

    private fun installFeatureHooks() {
        try {
            if (isLegacySliderVersion()) {
                if (FeatureFlagStore.isSlideCaptchaEnabled()) {
                    initSimplePageManager()
                }
            } else {
                PuzzleCaptchaHook.install(classLoader)
                registerPageCaptchaHandler()
            }
        } catch (t: Throwable) {
            Log.printStackTrace("$TAG#installFeatureHooks", t)
        }
    }

    private fun registerPageCaptchaHandler() {
        try {
            val legacy = Captcha1Handler()
            SimplePageManager.addHandler(
                "com.alipay.mobile.nebulax.xriver.activity.XRiverActivity",
                SimplePageManager.ActivityFocusHandler { activity, root ->
                    if (!FeatureFlagStore.isSlideCaptchaEnabled()) {
                        return@ActivityFocusHandler false
                    }
                    if (PuzzleCaptchaSolver.isHandling()) {
                        Log.i(TAG, "XRiver 拼图自动验证进行中，暂缓本地滑动")
                        return@ActivityFocusHandler true
                    }
                    legacy.handleActivity(activity, root)
                }
            )
        } catch (t: Throwable) {
            Log.printStackTrace("$TAG#registerPageCaptchaHandler", t)
        }
    }

    private fun initSimplePageManager() {
        if (legacySliderInstalled) {
            return
        }
        if (shouldEnableSimplePageManager()) {
            SimplePageManager.enableWindowMonitoring(classLoader)
            SimplePageManager.addHandler(
                "com.alipay.mobile.nebulax.xriver.activity.XRiverActivity",
                Captcha1Handler()
            )
            SimplePageManager.addHandler(
                "com.eg.android.AlipayGphone.AlipayLogin",
                Captcha2Handler()
            )
            legacySliderInstalled = true
        }
    }

    private fun shouldEnableSimplePageManager(): Boolean {
        if (alipayVersion.toString().isEmpty()) {
            return false
        }
        if (!isLegacySliderVersion()) {
            Log.record(
                "目标应用版本[$alipayVersion]高于[$LEGACY_SLIDER_MAX_VERSION]，改用拼图/RDS Hook 实现"
            )
            return false
        }
        return true
    }

    private fun isLegacySliderVersion(): Boolean {
        if (alipayVersion.toString().isEmpty()) {
            return false
        }
        return alipayVersion.compareTo(AlipayVersion(LEGACY_SLIDER_MAX_VERSION)) <= 0
    }'''

patch('app/src/main/java/io/github/aoguai/sesameag/hook/ApplicationHook.kt', [
    (
        'import io.github.aoguai.sesameag.util.Log.error',
        'import io.github.aoguai.sesameag.util.FeatureFlagStore\nimport io.github.aoguai.sesameag.util.Log.error',
    ),
    (
        '        const val TAG: String = "ApplicationHook" // 简化TAG',
        '        const val TAG: String = "ApplicationHook" // 简化TAG\n\n        const val LEGACY_SLIDER_MAX_VERSION: String = "10.6.58.99999"\n        private val featureHooksScheduled = AtomicBoolean(false)\n        private var legacySliderInstalled = false',
    ),
    (
        '        internal fun requireXposedInterface(): XposedInterface = frameworkInterface ?: throw IllegalStateException("XposedInterface 未初始化")',
        '        internal fun requireXposedInterface(): XposedInterface = frameworkInterface ?: throw IllegalStateException("XposedInterface 未初始化")\n\n        @JvmStatic\n        fun getXposedInterface(): XposedInterface = requireXposedInterface()\n\n        @JvmStatic\n        fun getContext(): Context? = appContext\n\n        @JvmStatic\n        fun getProcessName(): String? = finalProcessName\n\n        @JvmStatic\n        fun getClassLoader(): ClassLoader? = classLoader',
    ),
    (
        '                        initVersionInfo(packageName)',
        '                        initVersionInfo(packageName)\n                        scheduleFeatureHooks()',
    ),
    (
        '    // --- 广播接收器 ---',
        feature_hooks_block + '\n\n    // --- 广播接收器 ---',
    ),
])

# ---- LogCatalog.kt：新增「风控日志」通道（技术排障） ----
patch('app/src/main/java/io/github/aoguai/sesameag/util/LogCatalog.kt', [
    (
        '    CAPTURE("抓包"),\n    SYSTEM("系统");',
        '    CAPTURE("抓包"),\n    RISK_CONTROL("风控"),\n    SYSTEM("系统");',
    ),
    (
        '        description = "Hook 请求响应、自定义 RPC 与抓包调试日志",\n'
        '        viewerGroup = LogViewerGroup.TECHNICAL,\n'
        '        visibleInViewer = true,\n'
        '    );',
        '        description = "Hook 请求响应、自定义 RPC 与抓包调试日志",\n'
        '        viewerGroup = LogViewerGroup.TECHNICAL,\n'
        '        visibleInViewer = true,\n'
        '    ),\n'
        '    RISK_CONTROL(\n'
        '        loggerName = "risk_control",\n'
        '        displayName = "风控日志",\n'
        '        moduleDomain = LogModuleDomain.SYSTEM,\n'
        '        techKind = LogTechKind.RISK_CONTROL,\n'
        '        description = "滑块/拼图验证与「人气太旺啦」限流命中时，记录触发时的模块与功能",\n'
        '        viewerGroup = LogViewerGroup.TECHNICAL,\n'
        '        visibleInViewer = true,\n'
        '    );',
    ),
], optional=True)

# ---- Log.kt：抓取最近业务活动 + 新增 risk() 写入风控通道 ----
patch('app/src/main/java/io/github/aoguai/sesameag/util/Log.kt', [
    (
        '    private fun write(channel: LogChannel, severity: Severity, msg: String, type: Int = 1) {\n'
        '        if (channel.mirrorToRecord && type == 1) {',
        '    private fun write(channel: LogChannel, severity: Severity, msg: String, type: Int = 1) {\n'
        '        RiskControlMonitor.noteActivity(channel, msg)\n'
        '        if (channel.mirrorToRecord && type == 1) {',
    ),
    (
        '    private fun business(channel: LogChannel, msg: String, type: Int = 1) {\n'
        '        write(channel, Severity.INFO, msg, type)\n'
        '    }',
        '    private fun business(channel: LogChannel, msg: String, type: Int = 1) {\n'
        '        write(channel, Severity.INFO, msg, type)\n'
        '    }\n\n'
        '    /** 风控日志：独立通道，不与业务日志掺杂 */\n'
        '    @JvmStatic\n'
        '    fun risk(msg: String) {\n'
        '        write(LogChannel.RISK_CONTROL, Severity.INFO, msg)\n'
        '    }\n\n'
        '    @JvmStatic\n'
        '    fun risk(tag: String, msg: String) {\n'
        '        risk(formatTaggedMessage(tag, msg))\n'
        '    }',
    ),
], optional=True)

# ---- RpcOfflineRisk.kt：命中风控/验证时写「风控日志」 ----
patch('app/src/main/java/io/github/aoguai/sesameag/util/RpcOfflineRisk.kt', [
    (
        '        if (!isOfflineRisk(code, message)) {\n'
        '            return false\n'
        '        }\n'
        '        if (!ApplicationHookConstants.isOffline()) {',
        '        if (!isOfflineRisk(code, message)) {\n'
        '            return false\n'
        '        }\n'
        '        // 风控日志：无论是否已处于离线态都按「模块+功能」记录一次，便于定位触发源。\n'
        '        RiskControlMonitor.reportRisk(source, code, message)\n'
        '        if (!ApplicationHookConstants.isOffline()) {',
    ),
], optional=True)

# ---- RequestManager.kt：任何 RPC 响应命中风控/验证都写「风控日志」（覆盖余额宝/提现/游戏中心等） ----
patch('app/src/main/java/io/github/aoguai/sesameag/hook/RequestManager.kt', [
    (
        '            val response = runCatching { JSONObject(result) }.getOrNull()\n'
        '            if (response != null && (RpcDailyCircuit.isStopResponse(response) || RpcOfflineRisk.isHardBlocked(response))) {',
        '            val response = runCatching { JSONObject(result) }.getOrNull()\n'
        '            if (response != null) {\n'
        '                // 风控日志：所有经 RequestManager 的 RPC 命中风控/验证时留痕，并带上具体方法与调用位置。\n'
        '                val riskCode = RpcOfflineRisk.extractCode(response)\n'
        '                val riskMessage = RpcOfflineRisk.extractMessage(response)\n'
        '                if (RpcOfflineRisk.isOfflineRisk(riskCode, riskMessage)) {\n'
        '                    RiskControlMonitor.reportRisk(methodLog, riskCode, riskMessage)\n'
        '                }\n'
        '            }\n'
        '            if (response != null && (RpcDailyCircuit.isStopResponse(response) || RpcOfflineRisk.isHardBlocked(response))) {',
    ),
    (
        'import io.github.aoguai.sesameag.util.RpcOfflineRisk',
        'import io.github.aoguai.sesameag.util.RiskControlMonitor\n'
        'import io.github.aoguai.sesameag.util.RpcOfflineRisk',
    ),
], optional=True)

# ---- AntForest.kt：蚂蚁森林「您暂时无法使用蚂蚁森林，请X天后再试」受限检测（GR v2.0.1 第6条） ----
patch('app/src/main/java/io/github/aoguai/sesameag/task/antForest/AntForest.kt', [
    (
        '    private val rebornScanLimitReached = AtomicBoolean(false)\n    private var tryCountInt: Int? = null',
        '''    /** 蚂蚁森林账号受限提示文案（"您暂时无法使用蚂蚁森林，请X天后再试…"）。 */
    private val FOREST_RESTRICT_NOTICE = "暂时无法使用蚂蚁森林"

    /** 当日出现账号受限的标识，出现后当天不再尝试好友浇水和收取好友/PK能量。 */
    private val FOREST_RESTRICT_FLAG = "AntForest::restricted"

    /** 账号受限原文的缓存键，跳过日志里带上服务端原文（含具体天数）。 */
    private val FOREST_RESTRICT_TIP_KEY = "ForestRestrictTip"

    /** 未记录到服务端原文时使用的提示文案。 */
    private val FOREST_RESTRICT_DEFAULT_TIP =
        "您暂时无法使用蚂蚁森林，请4天后再试，同时遵守《蚂蚁森林用户使用须知》"

    /** 账号受限提示原文，用于在跳过日志中告诉用户原因和天数。 */
    private fun forestRestrictTip(): String {
        val tip = RuntimeInfo.getInstance().getString(FOREST_RESTRICT_TIP_KEY)
        return if (tip.isEmpty()) FOREST_RESTRICT_DEFAULT_TIP else tip
    }

    /** 当天是否已出现账号受限。 */
    private fun isForestRestricted(): Boolean = Status.hasFlagToday(FOREST_RESTRICT_FLAG)

    /**
     * 从浇水/收取能量的返回文案中识别账号限制，并打上当天标识；
     * 当天只提示一次。
     */
    private fun checkForestRestrict(resultDesc: String?) {
        if (resultDesc.isNullOrBlank() || !resultDesc.contains(FOREST_RESTRICT_NOTICE)) return
        if (isForestRestricted()) return
        Log.record("蚂蚁森林🚫$resultDesc，今日不再进行好友浇水和收取好友/PK能量（组队/真爱合种除外）")
        RuntimeInfo.getInstance().put(FOREST_RESTRICT_TIP_KEY, resultDesc)
        Status.setFlagToday(FOREST_RESTRICT_FLAG)
    }

    private val rebornScanLimitReached = AtomicBoolean(false)
    private var tryCountInt: Int? = null''',
    ),
    (
        '    private fun collectWater(wateringBubble: JSONObject) {\n        try {\n            val friendId = wateringBubble.optString("userId")',
        '    private fun collectWater(wateringBubble: JSONObject) {\n        try {\n            if (isForestRestricted()) {\n                Log.forest("蚂蚁森林🚫" + forestRestrictTip() + "，跳过收取浇水能量")\n                return\n            }\n            val friendId = wateringBubble.optString("userId")',
    ),
    (
        '    private fun collectReturnEnergy(wateringBubble: JSONObject) {\n        try {\n            val friendId = wateringBubble.getString("userId")',
        '    private fun collectReturnEnergy(wateringBubble: JSONObject) {\n        try {\n            if (isForestRestricted()) {\n                Log.forest("蚂蚁森林🚫" + forestRestrictTip() + "，跳过收取复活回赠能量")\n                return\n            }\n            val friendId = wateringBubble.getString("userId")',
    ),
    (
        '                Log.forest(successMessage + "失败:" + joEnergy.optString("resultDesc"))\n                Log.forest(response)\n                return null',
        '                val resultDesc = joEnergy.optString("resultDesc")\n                Log.forest(successMessage + "失败:" + resultDesc)\n                Log.forest(response)\n                checkForestRestrict(resultDesc)\n                return null',
    ),
    (
        '            if (usingUserProps.length() == 0) return\n\n            for (i in 0..<usingUserProps.length()) {',
        '            if (usingUserProps.length() == 0) return\n\n            if (isForestRestricted()) {\n                Log.forest("蚂蚁森林🚫" + forestRestrictTip() + "，跳过收取炸弹卡能量")\n                return\n            }\n\n            for (i in 0..<usingUserProps.length()) {',
    ),
    (
        '                Log.forest("waterFriends: 浇水总开关关闭，跳过好友浇水")\n                return\n            }\n            val taskUid = UserMap.currentUid',
        '                Log.forest("waterFriends: 浇水总开关关闭，跳过好友浇水")\n                return\n            }\n            if (isForestRestricted()) {\n                Log.forest("蚂蚁森林🚫" + forestRestrictTip() + "，跳过好友浇水")\n                return\n            }\n            val taskUid = UserMap.currentUid',
    ),
], optional=True)

print("=== 自定义改动应用完成 ===")
PYEOF
