/*
 * Copyright 2021 Green Mushroom
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *     required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.gm.cleaner.plugin.xposed.hooker

import android.net.Uri
import android.os.Bundle
import io.github.libxposed.api.XposedInterface
import me.gm.cleaner.plugin.util.L
import me.gm.cleaner.plugin.xposed.InvokerCache
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap
import android.content.ContentProvider
import java.util.function.Consumer

interface MediaProviderHooker {
    /**
     * 本 generation 的 ORIGIN 调用器缓存（由 XposedInit 注入，见 [InvokerCache]）。
     *
     * 拦截器里对 MediaProvider 内部方法的每次调用都经由它：命中缓存后不再有反射解析，
     * 而且是「直接调原始方法」，不会重新进入我们自己的 hook。
     */
    val invokers: InvokerCache

    companion object {

        /**
         * getQueryBuilder 的解析结果：方法 + 调用它需要的形状信息。
         *
         * 原先每次调用都要读一遍 parameterTypes 再分派；这里把「怎么调」一次性算好，
         * 之后热路径只剩一次 invoker 调用（没有反射解析，也没有 Method.invoke）。
         */
        class QueryBuilderPlan(
            val method: Method,
            val arity: Int,
            /** 6 参重载末尾参数是 Optional 时传 Optional.empty，否则传 null */
            val optionalLast: Boolean,
            /** 4 参重载里 uri 是否排在第 2 个参数位置 */
            val uriSecond: Boolean,
        )

        private val builderPlans = ConcurrentHashMap<Class<*>, Optional<QueryBuilderPlan>>()

        internal fun builderPlan(methods: List<Method>): QueryBuilderPlan? {
            val int = java.lang.Integer.TYPE
            val m = methods.filter { method ->
                val p = method.parameterTypes
                p.size in 4..6 && p[0] == int && p[3] == Bundle::class.java &&
                    ((p[1] == int && p[2] == Uri::class.java) ||
                        (p.size == 4 && p[1] == Uri::class.java && p[2] == int)) &&
                    (p.size < 5 || p[4] == Consumer::class.java) &&
                    (p.size < 6 || !p[5].isPrimitive) && !method.returnType.isPrimitive
            }.minByOrNull { if (it.parameterCount == 5) 0 else it.parameterCount } ?: return null
            val p = m.parameterTypes
            return QueryBuilderPlan(m, p.size, p.last() == Optional::class.java, p[1] == Uri::class.java)
        }

        // ---- 反射结果缓存 ----------------------------------------------------
        // findMethodUp / findFieldUp / isFuseThread 都跑在每次拦截的热路径上（一次查询/插入
        // 会调用多次），而「沿继承链 getDeclaredMethod + 抛 NoSuchMethodException」是这里最贵
        // 的操作。上游 ec87988 为此引入了 Reflection 缓存，这里用同样的思路做最小实现：
        // key 是稳定的 (owner, name, 参数类型)，MediaProvider 进程存活期间不会失效。
        private const val CACHE_LIMIT = 512

        private data class MethodKey(val owner: Class<*>, val name: String, val types: List<Class<*>>)

        private val methodCache = ConcurrentHashMap<MethodKey, Optional<Method>>()
        private val methodsUpCache = ConcurrentHashMap<Pair<Class<*>, String>, List<Method>>()
        private val fieldCache = ConcurrentHashMap<Pair<Class<*>, String>, Optional<Field>>()
        private val classCache = ConcurrentHashMap<Pair<ClassLoader?, String>, Class<*>>()
        private val zeroArgMethodCache = ConcurrentHashMap<Pair<Class<*>, String>, Optional<Method>>()

        /**
         * 每线程 FUSE 探测结果。
         *
         * native_is_fuse_thread() 回答的是「当前线程是不是原生 FUSE 守护线程」，
         * 而线程的角色在进程生命周期内不变（binder 服务线程池的线程不会是 FUSE 守护线程），
         * 所以每个线程探测一次就够。没有这个缓存时，每次拦截都要付一次反射静态调用。
         */
        private val fuseThreadState = ThreadLocal<Boolean?>()

        /**
         * 按名查 0 参方法，等价于 clazz.methods.firstOrNull { it.name == name && it.parameterCount == 0 }，
         * 但结果（包括未命中）会被缓存。
         *
         * javaClass.methods 每次调用都会复制整个方法数组，而 callingUid 在每次 scan_file 都会走；
         * 这里按具体类缓存，避免热路径上反复扫描 + 复制。
         */
        fun findZeroArgMethodQuiet(clazz: Class<*>, name: String): Method? {
            val key = clazz to name
            zeroArgMethodCache[key]?.let { return it.orElse(null) }
            val found = clazz.methods.firstOrNull { it.name == name && it.parameterCount == 0 }
            if (zeroArgMethodCache.size >= CACHE_LIMIT) zeroArgMethodCache.clear()
            zeroArgMethodCache[key] = Optional.ofNullable(found)
            return found
        }

        /** 类查找缓存（FuseDaemon / DatabaseUtils 这类每个进程只加载一次） */
        fun findClassCached(name: String, loader: ClassLoader?): Class<*> {
            val key = loader to name
            classCache[key]?.let { return it }
            val loaded = Class.forName(name, false, loader)
            if (classCache.size >= CACHE_LIMIT) classCache.clear()
            classCache[key] = loaded
            return loaded
        }
    }

    fun dlog(message: String) = L.dlog(message)

    /**
     * 向上递归查找方法（含父类），替代旧 XposedHelpers.callMethod 的查找行为。
     * 仅在当前类用 getDeclaredMethod 查找会漏掉父类方法，导致回归。
     */
    fun findMethodUp(clazz: Class<*>, name: String, vararg paramTypes: Class<*>): Method? {
        val key = MethodKey(clazz, name, paramTypes.toList())
        methodCache[key]?.let { return it.orElse(null) }
        val found = lookupMethodUp(clazz, name, paramTypes)
        if (methodCache.size >= CACHE_LIMIT) methodCache.clear()
        methodCache[key] = Optional.ofNullable(found)
        return found
    }

    private fun lookupMethodUp(clazz: Class<*>, name: String, paramTypes: Array<out Class<*>>): Method? {
        var c: Class<*>? = clazz
        while (c != null && c != Any::class.java && c != Object::class.java) {
            try {
                val m = c.getDeclaredMethod(name, *paramTypes)
                m.isAccessible = true
                return m
            } catch (_: NoSuchMethodException) {
                // 继续向父类查找
            }
            c = c.superclass
        }
        L.e("MediaProviderHooker", "findMethodUp FAILED: $name(${
            paramTypes.joinToString(", ") { it.simpleName }
        }) on ${clazz.name} and its superclasses")
        return null
    }

    /**
     * 向上递归查找方法（按名匹配，含父类），用于 getQueryBuilder 这类多候选场景。
     */
    fun findMethodsUp(clazz: Class<*>, name: String): List<Method> {
        val key = clazz to name
        methodsUpCache[key]?.let { return it }
        val result = mutableListOf<Method>()
        var c: Class<*>? = clazz
        while (c != null && c != Any::class.java && c != Object::class.java) {
            c.declaredMethods.forEach { m ->
                if (m.name == name) {
                    m.isAccessible = true
                    result.add(m)
                }
            }
            c = c.superclass
        }
        if (methodsUpCache.size >= CACHE_LIMIT) methodsUpCache.clear()
        methodsUpCache[key] = result
        return result
    }

    /**
     * 向上递归查找字段（含父类），替代旧 XposedHelpers.getObjectField 的查找行为。
     */
    fun findFieldUp(clazz: Class<*>, name: String): Field? {
        val key = clazz to name
        fieldCache[key]?.let { return it.orElse(null) }
        val found = lookupFieldUp(clazz, name)
        if (fieldCache.size >= CACHE_LIMIT) fieldCache.clear()
        fieldCache[key] = Optional.ofNullable(found)
        return found
    }

    private fun lookupFieldUp(clazz: Class<*>, name: String): Field? {
        var c: Class<*>? = clazz
        while (c != null && c != Any::class.java && c != Object::class.java) {
            try {
                val f = c.getDeclaredField(name)
                f.isAccessible = true
                return f
            } catch (_: NoSuchFieldException) {
                // 继续向父类查找
            }
            c = c.superclass
        }
        L.e("MediaProviderHooker", "findFieldUp FAILED: $name on ${clazz.name} and its superclasses")
        return null
    }

    private fun resolveQueryBuilderMethod(thisObject: Any): QueryBuilderPlan? {
        val owner = thisObject.javaClass
        builderPlans[owner]?.let { return it.orElse(null) }
        val plan = builderPlan(findMethodsUp(owner, "getQueryBuilder"))
        if (builderPlans.size >= CACHE_LIMIT) builderPlans.clear()
        builderPlans[owner] = Optional.ofNullable(plan)
        if (plan == null) L.e("MediaProviderHooker", "No compatible getQueryBuilder on "+owner.name)
        return plan
    }

    fun callGetQueryBuilder(
        thisObject: Any, type: Int, table: Int, uri: Uri, query: Bundle,
        honoredArgs: java.util.function.Consumer<String>
    ): Any? {
        val plan = resolveQueryBuilderMethod(thisObject) ?: return null
        val m = plan.method

        return try {
            when (plan.arity) {
                6 -> invokers.invokeOrigin(
                    m, thisObject, type, table, uri, query, honoredArgs,
                    if (plan.optionalLast) Optional.empty<Any>() else null
                )
                5 -> invokers.invokeOrigin(m, thisObject, type, table, uri, query, honoredArgs)
                4 -> if (plan.uriSecond) invokers.invokeOrigin(m, thisObject, type, uri, table, query)
                     else invokers.invokeOrigin(m, thisObject, type, table, uri, query)
                else -> null
            }
        } catch (t: Throwable) {
            val cause = if (t is java.lang.reflect.InvocationTargetException) t.targetException else t
            dlog("Error invoking getQueryBuilder: $cause")
            null
        }
    }

    fun callGetQueryBuilderDelete(
        thisObject: Any, type: Int, match: Int, uri: Uri, extras: Bundle
    ): Any? {
        val plan = resolveQueryBuilderMethod(thisObject) ?: return null
        val m = plan.method

        return try {
            when (plan.arity) {
                6 -> invokers.invokeOrigin(
                    m, thisObject, type, match, uri, extras, null,
                    if (plan.optionalLast) Optional.empty<Any>() else null
                )
                5 -> invokers.invokeOrigin(m, thisObject, type, match, uri, extras, null)
                4 -> if (plan.uriSecond) invokers.invokeOrigin(m, thisObject, type, uri, match, extras)
                     else invokers.invokeOrigin(m, thisObject, type, match, uri, extras)
                else -> null
            }
        } catch (t: Throwable) {
            val cause = if (t is java.lang.reflect.InvocationTargetException) t.targetException else t
            dlog("Error invoking getQueryBuilder (Delete): $cause")
            null
        }
    }

    fun XposedInterface.Chain.ensureMediaProvider() {
        // attachInfo 已按 authority 筛选。厂商实现的声明类可能位于其它包。
        require(thisObject is ContentProvider && executable.declaringClass.isInstance(thisObject))
    }

    /** 线程角色不随时间变化：首次探测后记住结果，之后只剩一次 ThreadLocal.get()。 */
    val XposedInterface.Chain.isFuseThread: Boolean
        get() = fuseThreadState.get() ?: probeFuseThread().also { fuseThreadState.set(it) }

    private fun XposedInterface.Chain.probeFuseThread(): Boolean = try {
        // 类查找与方法查找都走缓存：这是每次拦截都会走的热路径
        val fuseDaemonCls = findClassCached(
            "com.android.providers.media.fuse.FuseDaemon",
            thisObject?.javaClass?.classLoader,
        )
        val nativeIsFuseThread = findMethodUp(fuseDaemonCls, "native_is_fuse_thread")
        if (nativeIsFuseThread == null) {
            fallbackIsFuseThread()
        } else {
            nativeIsFuseThread.invoke(null) as Boolean
        }
    } catch (e: ClassNotFoundException) {
        fallbackIsFuseThread()
    } catch (e: Throwable) {
        dlog("Unexpected error checking FUSE thread: $e")
        false  // Default to false to avoid blocking legitimate queries
    }

    /**
     * Android 16+ 可能改了 FUSE 架构（FuseDaemon 不再有 native_is_fuse_thread），
     * 退回用 MediaProvider 自己的 isFuseThread() 判断。
     */
    private fun XposedInterface.Chain.fallbackIsFuseThread(): Boolean = try {
        val thisObj = thisObject ?: return false
        val isFuseThread = findMethodUp(thisObj.javaClass, "isFuseThread") ?: return false
        isFuseThread.invoke(thisObj) as Boolean
    } catch (e: Throwable) {
        // If we cannot determine, default to false to avoid blocking legitimate queries
        dlog("Cannot determine FUSE thread status, assuming NOT FUSE thread: $e")
        false
    }

    val XposedInterface.Chain.isSystemCallingPackage: Boolean
        get() {
            val pkg = callingPackage
            return pkg in MediaTables.SYSTEM_CALLING_PACKAGES
        }

    val XposedInterface.Chain.callingPackage: String
        get() {
            ensureMediaProvider()
            val provider = thisObject as ContentProvider
            val pkg = try {
                val field = findFieldUp(provider.javaClass, "mCallingIdentity")
                val identity = (field?.get(provider) as? ThreadLocal<*>)?.get()
                identity?.let { caller ->
                    findMethodUp(caller.javaClass, "getPackageName")?.let {
                        invokers.invokeOrigin(it, caller) as? String
                    }
                }
            } catch (t: Throwable) {
                if (L.isDebug) dlog("Calling identity unavailable: $t")
                null
            }
            return pkg?.takeIf { it.isNotBlank() } ?: runCatching { provider.callingPackage }.getOrNull().orEmpty()
        }

    /**
     * 调用方 uid（QUERY 请求的主体：发起 scan_file 的应用，**不是** MediaProvider 自己的 uid）。
     *
     * 取值顺序与 [callingPackage] 同源：`MediaProvider.CallingIdentity` 的 getUid() → 字段 uid →
     * `Binder.getCallingUid()`（只在非 FUSE 线程可信：FUSE 线程上没有 binder 调用者）。
     * 取不到返回 -1，调用方应跳过 QUERY、直接走本地规则。
     */
    val XposedInterface.Chain.callingUid: Int
        get() {
            ensureMediaProvider()
            val thisObj = thisObject ?: return -1
            try {
                val field = findFieldUp(thisObj.javaClass, "mCallingIdentity")
                if (field != null) {
                    val identity = (field.get(thisObj) as? ThreadLocal<*>)?.get()
                    if (identity != null) {
                        // Android 16 的 LocalCallingIdentity 只有字段 uid；旧版本是 getUid()。
                        // 这里**不能**用 findMethodUp/findFieldUp 试探：它们不命中会打 ERROR，
                        // 而 scan_file 每次都会走这里，等于给热路径加日志噪音。
                        findFieldUp(identity.javaClass, "uid")?.let {
                            return it.getInt(identity)
                        }
                        // 0 参 getUid 的查找走缓存（未命中同样缓存），不再每次复制 methods 数组
                        findZeroArgMethodQuiet(identity.javaClass, "getUid")?.let {
                            return invokers.invokeOrigin(it, identity) as? Int ?: -1
                        }
                    }
                }
            } catch (t: Throwable) {
                if (L.isDebug) dlog("callingUid via identity failed: $t")
            }
            return try {
                if (isFuseThread) -1 else android.os.Binder.getCallingUid()
            } catch (t: Throwable) {
                -1
            }
        }

    val XposedInterface.Chain.isCallingPackageAllowedHidden: Boolean
        get() {
            ensureMediaProvider()
            val thisObj = thisObject ?: return false
            val method = findMethodUp(thisObj.javaClass, "isCallingPackageAllowedHidden")
                ?: return false
            return invokers.invokeOrigin(method, thisObj) as Boolean
        }

    fun XposedInterface.Chain.matchUri(uri: Uri, allowHidden: Boolean): Int {
        ensureMediaProvider()
        val thisObj = thisObject ?: return -1
        val method = findMethodUp(
            thisObj.javaClass, "matchUri", Uri::class.java, java.lang.Boolean.TYPE
        ) ?: return -1
        return invokers.invokeOrigin(method, thisObj, uri, allowHidden) as Int
    }
}