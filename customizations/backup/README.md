# 验证码滑动方案备份与回退

## 备份内容（2026-12-02，A+B 改造前）

| 备份文件 | 原文件 |
|---|---|
| `PuzzleSwipe.java.bak` | `customizations/captcha/hook/PuzzleSwipe.java` |
| `MotionEventSimulator.java.bak` | `customizations/captcha/hook/MotionEventSimulator.java` |
| `PuzzleCaptchaSolver.java.bak` | `customizations/captcha/hook/PuzzleCaptchaSolver.java` |
| `PuzzleCaptchaHook.java.bak` | `customizations/captcha/hook/PuzzleCaptchaHook.java` |

备份的是**改造前的纯 `dispatchTouchEvent` 方案**（isTrusted=false，轨迹拟真但非系统级注入）。

## 回退方法

```bash
cd /workspace
cp customizations/backup/PuzzleSwipe.java.bak        customizations/captcha/hook/PuzzleSwipe.java
cp customizations/backup/MotionEventSimulator.java.bak customizations/captcha/hook/MotionEventSimulator.java
# 新增文件在回退时删除
rm -f customizations/captcha/hook/TouchInjector.java
```

回退后 `PuzzleSwipe` 不再引用 `TouchInjector`，可直接编译。`PuzzleCaptchaSolver` / `PuzzleCaptchaHook` 本次未改动，备份仅作保险。

## A+B 改造要点

- **A（系统级注入）**：`TouchInjector` 优先 `Instrumentation.sendPointerSync`，事件进系统输入管线，页面侧 `isTrusted=true`；失败则本进程内永久降级 `DIRECT`。
- **B（物理属性拟真）**：压力按阶段 0.86→0.97→0.93→0.88 并带 ±0.03 抖动（不再是恒定 1.00）；接触面积与压力正相关；`toolMajor/Minor` 30~46px 且长短轴有差异；抬指时压力归零、面积收缩。
- **坐标语义变更**：`PuzzleSwipe.send` 由「视图内坐标」改为「屏幕绝对坐标」，因为 `sendPointerSync` 走系统管线需要屏幕坐标。四处调用点（DOWN/MOVE/UP/CANCEL）已同步改。
- **诊断**：`watchAutoSwipe` / `reportAutoSwipe` 复用既有 `JS_WATCH`/`JS_TAIL`，拖动后把页面侧 `isTrusted`、`force`、`radiusX/Y`、帧间隔读回日志，用于验证 A 是否真的生效。
