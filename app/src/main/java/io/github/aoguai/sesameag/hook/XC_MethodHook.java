package io.github.aoguai.sesameag.hook;

import java.lang.reflect.Member;

/**
 * libxposed 下的 XC_MethodHook 兼容类。
 *
 * <p>迁移自 GR 的验证码模块大量使用 de.robv 的 XC_MethodHook（before/after 模型），
 * 而 AG 的 dev 分支已切换到 libxposed（intercept/chain 模型）。本类提供与 de.robv
 * 相同形状的抽象基类，由 {@link XpCompatEngine} 在底层桥接到 libxposed。</p>
 */
public abstract class XC_MethodHook {

    /**
     * 在方法体执行前回调。
     * 调用 {@link MethodHookParam#setResult(Object)} 或
     * {@link MethodHookParam#setThrowable(Throwable)} 可短路原方法执行。
     */
    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
    }

    /**
     * 在方法体执行后回调（含被短路的情况）。
     * 可在此读取/覆盖返回值和异常。
     */
    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
    }

    /**
     * 回调参数，字段/方法与 de.robv 的 MethodHookParam 保持兼容。
     */
    public static class MethodHookParam {
        /** 被 hook 的方法或构造器。 */
        public Member method;
        /** 方法的 this 对象；静态方法为 null；构造方法在 after 阶段为新建实例。 */
        public Object thisObject;
        /** 方法参数。 */
        public Object[] args;

        private Object result;
        private Throwable throwable;
        private boolean returnEarly;

        public Object getResult() {
            return result;
        }

        public void setResult(Object result) {
            this.result = result;
            this.returnEarly = true;
        }

        public Throwable getThrowable() {
            return throwable;
        }

        public void setThrowable(Throwable throwable) {
            this.throwable = throwable;
            this.returnEarly = true;
        }

        public Object getResultOrThrowable() throws Throwable {
            if (throwable != null) {
                throw throwable;
            }
            return result;
        }

        public boolean hasThrowable() {
            return throwable != null;
        }

        /* ------- 以下为 XpCompatEngine 内部使用，不构成 de.robv 公共 API ------- */

        boolean isReturnEarly() {
            return returnEarly;
        }

        void setResultDirect(Object result) {
            this.result = result;
        }

        void setThrowableDirect(Throwable throwable) {
            this.throwable = throwable;
        }
    }
}
