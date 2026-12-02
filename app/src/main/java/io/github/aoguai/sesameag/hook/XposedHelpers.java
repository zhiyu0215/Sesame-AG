package io.github.aoguai.sesameag.hook;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * libxposed 下的 XposedHelpers 兼容子集。
 *
 * <p>仅覆盖 GR 验证码迁移模块实际用到的静态方法：
 * findClass / findMethodExact / findConstructorExact / callMethod /
 * callStaticMethod / findAndHookMethod。查找与调用均基于纯反射实现，
 * 不依赖任何 de.robv 运行时。</p>
 */
public final class XposedHelpers {

    private XposedHelpers() {
    }

    public static Class<?> findClass(String className, ClassLoader classLoader) {
        try {
            return Class.forName(className, false, classLoader);
        } catch (ClassNotFoundException e) {
            throw new IllegalArgumentException("Class not found: " + className, e);
        }
    }

    public static Method findMethodExact(Class<?> clazz, String methodName, Class<?>... parameterTypes) {
        Class<?> current = clazz;
        while (current != null) {
            try {
                return current.getDeclaredMethod(methodName, parameterTypes);
            } catch (NoSuchMethodException ignored) {
                current = current.getSuperclass();
            }
        }
        try {
            return clazz.getMethod(methodName, parameterTypes);
        } catch (NoSuchMethodException e) {
            throw new NoSuchMethodError(e.getMessage());
        }
    }

    public static Constructor<?> findConstructorExact(Class<?> clazz, Class<?>... parameterTypes) {
        try {
            return clazz.getDeclaredConstructor(parameterTypes);
        } catch (NoSuchMethodException e) {
            throw new NoSuchMethodError(e.getMessage());
        }
    }

    public static Object callMethod(Object obj, String methodName, Object... args) {
        if (obj == null) {
            throw new NullPointerException("callMethod target is null");
        }
        Method method = findMethodBestMatch(obj.getClass(), methodName, args);
        try {
            method.setAccessible(true);
            return method.invoke(obj, args);
        } catch (IllegalAccessException | IllegalArgumentException e) {
            throw new IllegalArgumentException("Cannot call " + obj.getClass().getName() + "." + methodName, e);
        } catch (InvocationTargetException e) {
            throw wrapInvocationTarget(e);
        }
    }

    public static Object callStaticMethod(Class<?> clazz, String methodName, Object... args) {
        Method method = findMethodBestMatch(clazz, methodName, args);
        try {
            method.setAccessible(true);
            return method.invoke(null, args);
        } catch (IllegalAccessException | IllegalArgumentException e) {
            throw new IllegalArgumentException("Cannot call static " + clazz.getName() + "." + methodName, e);
        } catch (InvocationTargetException e) {
            throw wrapInvocationTarget(e);
        }
    }

    public static void findAndHookMethod(Class<?> clazz, String methodName, Object... parameterTypesAndCallback) {
        if (parameterTypesAndCallback.length == 0
                || !(parameterTypesAndCallback[parameterTypesAndCallback.length - 1] instanceof XC_MethodHook)) {
            throw new IllegalArgumentException("no callback defined");
        }

        XC_MethodHook callback = (XC_MethodHook) parameterTypesAndCallback[parameterTypesAndCallback.length - 1];
        Class<?>[] paramTypes = new Class<?>[parameterTypesAndCallback.length - 1];
        for (int i = 0; i < paramTypes.length; i++) {
            Object param = parameterTypesAndCallback[i];
            if (!(param instanceof Class<?>)) {
                throw new IllegalArgumentException("parameter type must be a Class, got: " + param);
            }
            paramTypes[i] = (Class<?>) param;
        }

        Method method = findMethodExact(clazz, methodName, paramTypes);
        XpCompatEngine.hookMethod(method, callback);
    }

    private static Method findMethodBestMatch(Class<?> clazz, String methodName, Object[] args) {
        List<Method> candidates = new ArrayList<>();
        Class<?> current = clazz;
        while (current != null) {
            for (Method method : current.getDeclaredMethods()) {
                if (method.getName().equals(methodName)
                        && method.getParameterTypes().length == args.length) {
                    candidates.add(method);
                }
            }
            current = current.getSuperclass();
        }

        for (Method method : candidates) {
            if (parametersMatch(method.getParameterTypes(), args)) {
                return method;
            }
        }
        if (!candidates.isEmpty()) {
            return candidates.get(0);
        }
        throw new NoSuchMethodError(clazz.getName() + "." + methodName + "(" + args.length + " args)");
    }

    private static boolean parametersMatch(Class<?>[] paramTypes, Object[] args) {
        for (int i = 0; i < args.length; i++) {
            Class<?> paramType = paramTypes[i];
            Object arg = args[i];
            if (arg == null) {
                if (paramType.isPrimitive()) {
                    return false;
                }
                continue;
            }
            Class<?> boxed = boxPrimitive(paramType);
            if (!boxed.isInstance(arg)) {
                return false;
            }
        }
        return true;
    }

    private static Class<?> boxPrimitive(Class<?> type) {
        if (!type.isPrimitive()) {
            return type;
        }
        if (type == int.class) return Integer.class;
        if (type == long.class) return Long.class;
        if (type == boolean.class) return Boolean.class;
        if (type == double.class) return Double.class;
        if (type == float.class) return Float.class;
        if (type == short.class) return Short.class;
        if (type == byte.class) return Byte.class;
        if (type == char.class) return Character.class;
        return type;
    }

    private static RuntimeException wrapInvocationTarget(InvocationTargetException e) {
        Throwable cause = e.getTargetException();
        if (cause instanceof RuntimeException) {
            return (RuntimeException) cause;
        }
        if (cause instanceof Error) {
            throw (Error) cause;
        }
        return new RuntimeException(cause);
    }
}
