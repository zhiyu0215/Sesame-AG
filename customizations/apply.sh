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

# 改动2.6: 复制风控日志统一出口（新增文件，日志中心-技术排障-风控日志）
RISKLOG_SRC="customizations/risklog/RiskLog.kt"
if [ -f "$RISKLOG_SRC" ]; then
    cp "$RISKLOG_SRC" "$UTIL_DST/RiskLog.kt"
    echo "✅ 已复制 RiskLog.kt -> $UTIL_DST/"
else
    echo "❌ 未找到 $RISKLOG_SRC，终止"
    exit 1
fi

# 改动3~7: 对 5 个「修改型」文件做精确锚点补丁（锚点缺失会显式失败，绝不静默跳过）
python3 - <<'PYEOF'
import sys

def patch(path, replacements):
    try:
        with open(path, 'r', encoding='utf-8') as f:
            text = f.read()
    except FileNotFoundError:
        print(f"❌ 文件不存在，无法打补丁: {path}", file=sys.stderr)
        sys.exit(1)
    for old, new in replacements:
        if old not in text:
            print(f"❌ 锚点未找到 in {path}: {old[:80]!r}", file=sys.stderr)
            sys.exit(1)
        text = text.replace(old, new, 1)
    with open(path, 'w', encoding='utf-8') as f:
        f.write(text)
    print(f"✅ 已应用补丁: {path}")

def patch_idempotent(path, marker, replacements):
    """幂等补丁：源码已含 marker 时跳过，避免重复应用叠加。"""
    with open(path, 'r', encoding='utf-8') as f:
        text = f.read()
    if marker in text:
        print(f"⏭ 已包含标记，跳过: {path}")
        return
    for old, new in replacements:
        if old not in text:
            print(f"❌ 锚点未找到 in {path}: {old[:80]!r}", file=sys.stderr)
            sys.exit(1)
        text = text.replace(old, new, 1)
    with open(path, 'w', encoding='utf-8') as f:
        f.write(text)
    print(f"✅ 已应用补丁: {path}")

# ---- Log.kt：给 e / record 加 @JvmOverloads，让 Java 少参调用可编译 ----
patch_idempotent('app/src/main/java/io/github/aoguai/sesameag/util/Log.kt', '@JvmOverloads\n    fun record(msg: String, type: Int = 1)', [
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
patch_idempotent('app/src/main/java/io/github/aoguai/sesameag/hook/Toast.kt', '@JvmStatic\n    fun show(message: String?, force: Boolean = false)', [
    (
        '    fun show(message: String?, force: Boolean = false) {',
        '    @JvmStatic\n    fun show(message: String?, force: Boolean = false) {',
    ),
])

# ---- TimeUtil.kt：新增 sleep（委托现有 sleepCompat） ----
patch_idempotent('app/src/main/java/io/github/aoguai/sesameag/util/TimeUtil.kt', 'fun sleep(millis: Long)', [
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
patch_idempotent('app/src/main/java/io/github/aoguai/sesameag/model/BaseModel.kt', 'captchaVerifyDelayMin', [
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
    (
        '            BooleanModelField("stayAwake", "保持唤醒", false).withDesc(',
        '            BooleanModelField("stayAwake", "保持唤醒", true).withDesc(',
    ),
])

# ---- SmartSchedulerManager.kt：保持唤醒开启时，等待期间也持锁，避免后台进程被冻结 ----
patch_idempotent('app/src/main/java/io/github/aoguai/sesameag/hook/keepalive/SmartSchedulerManager.kt', 'executionWakeLock = acquireWakeLock(finalDelay + 5000)', [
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
])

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

patch_idempotent('app/src/main/java/io/github/aoguai/sesameag/hook/ApplicationHook.kt', 'LEGACY_SLIDER_MAX_VERSION', [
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

# ---- 风控日志：通道注册（技术排障）+ Log 门面 ----
# 两处都是幂等补丁：源码已含风控通道 / risk 门面时自动跳过，重复应用不会叠加。
RISK_CATALOG_OLD = '''        description = "Hook 请求响应、自定义 RPC 与抓包调试日志",
        viewerGroup = LogViewerGroup.TECHNICAL,
        visibleInViewer = true,
    );'''
RISK_CATALOG_NEW = '''        description = "Hook 请求响应、自定义 RPC 与抓包调试日志",
        viewerGroup = LogViewerGroup.TECHNICAL,
        visibleInViewer = true,
    ),
    RISK(
        loggerName = "risk",
        displayName = "风控日志",
        moduleDomain = LogModuleDomain.COMMON,
        techKind = LogTechKind.RISK,
        description = "滑块/拼图验证与“人气太旺啦”等风控命中记录，精确到模块与具体功能",
        viewerGroup = LogViewerGroup.TECHNICAL,
        visibleInViewer = true,
    );'''
RISK_KIND_OLD = '    CAPTURE("抓包"),\n    SYSTEM("系统");'
RISK_KIND_NEW = '    CAPTURE("抓包"),\n    RISK("风控"),\n    SYSTEM("系统");'

patch_idempotent('app/src/main/java/io/github/aoguai/sesameag/util/LogCatalog.kt',
                 'loggerName = "risk"',
                 [(RISK_CATALOG_OLD, RISK_CATALOG_NEW), (RISK_KIND_OLD, RISK_KIND_NEW)])

RISK_LOG_OLD = '''    @JvmStatic
    fun capture(tag: String, msg: String) {
        capture(formatTaggedMessage(tag, msg))
    }'''
RISK_LOG_NEW = '''    @JvmStatic
    fun capture(tag: String, msg: String) {
        capture(formatTaggedMessage(tag, msg))
    }

    /**
     * 风控日志专用通道：滑块/拼图验证与“人气太旺啦”等风控命中只写这里，
     * 不与其它日志混写，便于在「日志中心-技术排障-风控日志」单独排查。
     */
    @JvmStatic
    fun risk(msg: String) {
        write(LogChannel.RISK, Severity.WARN, msg)
    }

    @JvmStatic
    fun risk(tag: String, msg: String) {
        risk(formatTaggedMessage(tag, msg))
    }'''

patch_idempotent('app/src/main/java/io/github/aoguai/sesameag/util/Log.kt',
                 'fun risk(msg: String)',
                 [(RISK_LOG_OLD, RISK_LOG_NEW)])

# ---- RpcOfflineRisk.kt：让 isAdTrafficRisk 覆盖真实的 217 / 61002 响应结构 ----
# 上游原实现要求 retCode 与 sspErrorCode 同时命中同一个对象，实际响应中二者常分处不同层级，
# 导致“人气太旺啦”永远判定不到、风控日志漏记。
AD_TRAFFIC_OLD = '''    fun isAdTrafficRisk(jsonObject: JSONObject): Boolean =
        sequenceOf(jsonObject, jsonObject.optJSONObject("resData"))
            .filterNotNull()
            .any { response ->
                response.optString("retCode") == XLIGHT_TRAFFIC_RESTRICTION_CODE &&
                    response.optString("sspErrorCode") == XLIGHT_TRAFFIC_RESTRICTION_SSP_CODE
            }'''

AD_TRAFFIC_NEW = '''    /**
     * 是否为“人气太旺啦”类风控（XLight 217 / 61002）。
     *
     * 真实响应里风控码不一定落在 `retCode` 上，也可能嵌在 `resData` / `result` 等子对象中，
     * 且 217 与 61002 未必同时出现在同一个对象上；因此按 [extractCode] 的字段集合递归匹配，
     * 任一命中即视为广告流量风控。
     */
    fun isAdTrafficRisk(jsonObject: JSONObject): Boolean =
        matchesAdTrafficCode(jsonObject, 0) ||
            jsonObject.optJSONObject("_taskFlowStopObject")?.let { matchesAdTrafficCode(it, 0) } == true

    /** 与 [extractCode] 保持一致的风控码字段集合。 */
    private val adTrafficCodeFields = arrayOf(
        "code", "resultCode", "errorCode", "retCode", "errCode", "error", "sspErrorCode",
    )

    /** 风控码可能出现的嵌套层级。 */
    private val adTrafficNestedKeys = arrayOf("resData", "result", "data", "extendInfo")

    private fun matchesAdTrafficCode(node: JSONObject?, depth: Int): Boolean {
        if (node == null || depth > 4) {
            return false
        }
        for (field in adTrafficCodeFields) {
            val value = node.optString(field).trim()
            if (value == XLIGHT_TRAFFIC_RESTRICTION_CODE || value == XLIGHT_TRAFFIC_RESTRICTION_SSP_CODE) {
                return true
            }
        }
        val message = extractMessage(node)
        if (message.contains("人气太旺") || message.contains("太旺")) {
            return true
        }
        for (key in adTrafficNestedKeys) {
            if (matchesAdTrafficCode(node.optJSONObject(key), depth + 1)) {
                return true
            }
        }
        return false
    }'''

patch_idempotent('app/src/main/java/io/github/aoguai/sesameag/util/RpcOfflineRisk.kt',
                 'matchesAdTrafficCode',
                 [(AD_TRAFFIC_OLD, AD_TRAFFIC_NEW)])

print("=== 自定义改动应用完成 ===")
PYEOF