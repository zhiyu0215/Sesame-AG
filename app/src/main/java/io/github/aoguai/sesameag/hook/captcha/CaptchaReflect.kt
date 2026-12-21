package io.github.aoguai.sesameag.hook.captcha

import io.github.aoguai.sesameag.util.Log
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * 自动验证功能专用的反射工具。
 *
 * 目标应用内部类名、字段名随版本变化，这里统一提供“探测不到就返回 null”的宽松访问，
 * 调用方必须把 null 当作“当前版本不支持该能力”，保持原流程不被破坏。
 */
internal object CaptchaReflect {
    private const val TAG = "CaptchaReflect"

    /** 按候选类名依次探测，返回第一个加载成功的类。 */
    fun firstClass(classLoader: ClassLoader, names: Array<String>): Class<*>? =
        names.firstNotNullOfOrNull { classByName(classLoader, it) }

    fun classByName(classLoader: ClassLoader, name: String): Class<*>? = runCatching {
        Class.forName(name, false, classLoader)
    }.getOrNull()

    // ---------------------------------------------------------------- 字段

    fun findField(clazz: Class<*>, name: String): Field? {
        var current: Class<*>? = clazz
        while (current != null) {
            runCatching {
                return current.getDeclaredField(name).apply { isAccessible = true }
            }
            current = current.superclass
        }
        return null
    }

    /** 按类型查找字段，用于混淆字段名不固定的场景。 */
    fun findFieldByType(clazz: Class<*>, type: Class<*>): Field? {
        var current: Class<*>? = clazz
        while (current != null) {
            current.declaredFields.firstOrNull { it.type == type }?.let {
                runCatching { it.isAccessible = true }
                return it
            }
            current = current.superclass
        }
        return null
    }

    fun allFields(clazz: Class<*>): List<Field> {
        val result = ArrayList<Field>()
        var current: Class<*>? = clazz
        while (current != null) {
            result.addAll(current.declaredFields)
            current = current.superclass
        }
        return result
    }

    fun readField(target: Any?, name: String): Any? {
        val owner = target ?: return null
        val field = findField(owner.javaClass, name) ?: return null
        return runCatching { field.get(owner) }.onFailure {
            Log.printStackTrace(TAG, "读取字段失败: ${owner.javaClass.name}#$name", it)
        }.getOrNull()
    }

    fun readStaticField(clazz: Class<*>, name: String): Any? {
        val field = findField(clazz, name) ?: return null
        return runCatching { field.get(null) }.getOrNull()
    }

    fun writeField(target: Any?, name: String, value: Any?): Boolean {
        val owner = target ?: return false
        val field = findField(owner.javaClass, name) ?: return false
        return runCatching {
            field.set(owner, value)
            true
        }.onFailure {
            Log.printStackTrace(TAG, "写入字段失败: ${owner.javaClass.name}#$name", it)
        }.getOrDefault(false)
    }

    // ---------------------------------------------------------------- 方法

    fun findMethod(clazz: Class<*>, name: String, vararg parameterTypes: Class<*>): Method? {
        var current: Class<*>? = clazz
        while (current != null) {
            runCatching {
                return current.getDeclaredMethod(name, *parameterTypes).apply { isAccessible = true }
            }
            current = current.superclass
        }
        return null
    }

    fun methodsNamed(clazz: Class<*>, name: String): List<Method> {
        val result = ArrayList<Method>()
        var current: Class<*>? = clazz
        while (current != null) {
            current.declaredMethods.filterTo(result) { it.name == name }
            current = current.superclass
        }
        return result
    }

    /** 按实参个数与类型兼容性匹配方法，用于签名不固定的混淆方法。 */
    fun findMethodLoosely(clazz: Class<*>, name: String, args: Array<out Any?>): Method? =
        methodsNamed(clazz, name).firstOrNull { method ->
            method.parameterCount == args.size &&
                method.parameterTypes.indices.all { index ->
                    isArgumentCompatible(method.parameterTypes[index], args[index])
                }
        }?.apply { isAccessible = true }

    fun findMethodByType(clazz: Class<*>, name: String, parameterType: Class<*>): Method? =
        methodsNamed(clazz, name).firstOrNull { method ->
            method.parameterCount == 1 && method.parameterTypes[0] == parameterType
        }?.apply { isAccessible = true }

    fun findSingleParamMethod(clazz: Class<*>, name: String, returnType: Class<*>? = null): Method? =
        methodsNamed(clazz, name).firstOrNull { method ->
            method.parameterCount == 1 && (returnType == null || method.returnType == returnType)
        }?.apply { isAccessible = true }

    fun call(target: Any?, name: String, vararg args: Any?): Any? {
        val owner = target ?: return null
        val method = findMethodLoosely(owner.javaClass, name, args) ?: return null
        return runCatching { method.invoke(owner, *args) }.onFailure {
            Log.printStackTrace(TAG, "调用方法失败: ${owner.javaClass.name}#$name", it)
        }.getOrNull()
    }

    fun callStatic(clazz: Class<*>, name: String, vararg args: Any?): Any? {
        val method = findMethodLoosely(clazz, name, args) ?: return null
        return runCatching { method.invoke(null, *args) }.onFailure {
            Log.printStackTrace(TAG, "调用静态方法失败: ${clazz.name}#$name", it)
        }.getOrNull()
    }

    fun invoke(target: Any?, method: Method, vararg args: Any?): Any? = runCatching {
        method.isAccessible = true
        method.invoke(target, *args)
    }.onFailure {
        Log.printStackTrace(TAG, "反射调用失败: ${method.name}", it)
    }.getOrNull()

    // ---------------------------------------------------------------- 构造

    fun constructors(clazz: Class<*>): List<Constructor<*>> =
        runCatching { clazz.declaredConstructors.toList() }.getOrDefault(emptyList())

    fun construct(clazz: Class<*>, vararg args: Any?): Any? {
        val constructor = constructors(clazz).firstOrNull { candidate ->
            candidate.parameterCount == args.size &&
                candidate.parameterTypes.indices.all { index ->
                    isArgumentCompatible(candidate.parameterTypes[index], args[index])
                }
        } ?: return null
        return runCatching {
            constructor.isAccessible = true
            constructor.newInstance(*args)
        }.onFailure {
            Log.printStackTrace(TAG, "构造实例失败: ${clazz.name}", it)
        }.getOrNull()
    }

    // ---------------------------------------------------------------- Hook

    /**
     * 安装一个 libxposed 拦截。
     *
     * `proceed()` 之后再处理即等价于经典 Xposed 的 afterHookedMethod；
     * 想要改返回值直接返回新值、不调用 proceed 即可（libxposed 102 的 Chain 没有 setResult）。
     */
    fun hook(
        xposed: XposedInterface,
        executable: Executable,
        interceptor: (XposedInterface.Chain) -> Any?,
    ): XposedInterface.HookHandle? = runCatching {
        xposed.hook(executable).intercept { chain -> interceptor(chain) }
    }.onFailure {
        Log.printStackTrace(TAG, "安装 Hook 失败: ${executable.name}", it)
    }.getOrNull()

    fun isStatic(executable: Executable): Boolean =
        Modifier.isStatic(executable.modifiers)

    // ---------------------------------------------------------------- 内部

    private fun isArgumentCompatible(parameterType: Class<*>, argument: Any?): Boolean {
        if (argument == null) return !parameterType.isPrimitive
        return boxType(parameterType).isAssignableFrom(boxType(argument.javaClass))
    }

    private fun boxType(type: Class<*>): Class<*> = when (type) {
        java.lang.Boolean.TYPE -> java.lang.Boolean::class.java
        java.lang.Byte.TYPE -> java.lang.Byte::class.java
        java.lang.Character.TYPE -> java.lang.Character::class.java
        java.lang.Short.TYPE -> java.lang.Short::class.java
        java.lang.Integer.TYPE -> java.lang.Integer::class.java
        java.lang.Long.TYPE -> java.lang.Long::class.java
        java.lang.Float.TYPE -> java.lang.Float::class.java
        java.lang.Double.TYPE -> java.lang.Double::class.java
        java.lang.Void.TYPE -> java.lang.Void::class.java
        else -> type
    }
}
