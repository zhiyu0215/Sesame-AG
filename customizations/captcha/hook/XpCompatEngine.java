package io.github.aoguai.sesameag.hook;

import io.github.libxposed.api.XposedInterface;

import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Member;

/**
 * Xposed 兼容引擎（libxposed 版）。
 *
 * <p>把 de.robv 风格的 {@link XC_MethodHook}（before/after）桥接到 libxposed 的
 * {@code hook(Executable).intercept(Hooker)} 模型。GR 验证码迁移模块统一通过本类
 * 进行方法/构造器 Hook。</p>
 */
public final class XpCompatEngine {

    private XpCompatEngine() {
    }

    private static XposedInterface xposed() {
        XposedInterface interfaceImpl = ApplicationHook.getXposedInterface();
        if (interfaceImpl == null) {
            throw new IllegalStateException("XposedInterface 未初始化");
        }
        return interfaceImpl;
    }

    /**
     * Hook 单个方法或构造器。
     */
    public static void hookMethod(Member method, XC_MethodHook callback) {
        xposed().hook((Executable) method).intercept(chain -> {
            XC_MethodHook.MethodHookParam param = new XC_MethodHook.MethodHookParam();
            param.method = method;
            param.thisObject = chain.getThisObject();
            param.args = chain.getArgs().toArray(new Object[0]);

            // ---- before ----
            boolean shortCircuit = false;
            try {
                callback.beforeHookedMethod(param);
            } catch (Throwable t) {
                param.setThrowableDirect(t);
                shortCircuit = true;
            }
            if (param.isReturnEarly()) {
                shortCircuit = true;
            }

            Object result = null;
            Throwable thrown = null;

            if (shortCircuit) {
                result = param.getResult();
                thrown = param.getThrowable();
            } else {
                try {
                    result = chain.proceed(param.args);
                } catch (Throwable t) {
                    thrown = t;
                }
                // 构造方法在 proceed 之后 this 指针才指向新实例；方法则无变化。
                param.thisObject = chain.getThisObject();
            }

            param.setResultDirect(result);
            if (thrown != null) {
                param.setThrowableDirect(thrown);
            }

            // ---- after ----
            try {
                callback.afterHookedMethod(param);
            } catch (Throwable t) {
                throw t;
            }

            Throwable finalThrowable = param.getThrowable();
            if (finalThrowable != null) {
                throw finalThrowable;
            }
            return param.getResult();
        });
    }

    /**
     * Hook 指定类的全部构造函数。
     */
    public static void hookAllConstructors(Class<?> hookClass, XC_MethodHook callback) {
        for (Constructor<?> constructor : hookClass.getDeclaredConstructors()) {
            hookMethod(constructor, callback);
        }
    }
}
