/*
 * Copyright 2021 Green Mushroom
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.gm.cleaner.plugin.xposed

import io.github.libxposed.api.XposedInterface
import me.gm.cleaner.plugin.util.L
import java.lang.reflect.Method
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

/**
 * 热路径反射调用的 ORIGIN 调用器缓存。
 *
 * 为什么要有它：拦截器里对 MediaProvider 内部方法的调用（getQueryBuilder / matchUri /
 * QueryBuilder.query / CallingIdentity.getPackageName …）原来都走 [Method.invoke]。
 * 一次 [Method.invoke] 要过 JNI 反射分派（带一次参数数组分配与访问检查），而这些方法在
 * 每次查询/插入/删除里都会被调用多次；更麻烦的是被 hook 过的方法再走 [Method.invoke] 会
 * 重新进入钩子链，模块自己调自己就变成重复执行规则。
 *
 * [XposedInterface.getInvoker] 拿到的是框架的直接调用句柄，切到 ORIGIN 之后只调用原始方法、
 * 跳过所有已注册 hook —— 与「在 MediaProvider 内部直接调这个方法」的语义一致。
 *
 * 缓存策略：
 * - 按 [Method] 缓存 Invoker（一个进程里的目标方法是个位数），命中后不再有任何反射解析；
 * - 解析失败（框架不支持 / 方法不可调用）记负缓存并退回 [Method.invoke]，
 *   行为与改造前完全一致，也不会每次重试失败路径；
 * - 每个实例绑定一个 [XposedInterface]（= 一个 generation 的模块实例）。热加载后新代码用
 *   新实例的新缓存，旧缓存由 [XposedInit.onHotReloading] 显式 [clear]。
 */
class InvokerCache(private val module: XposedInterface) {

    /** 值 empty 表示「这个 Method 没有可用的 Invoker，走反射」——负缓存。 */
    private val invokers =
        ConcurrentHashMap<Method, Optional<XposedInterface.Invoker<*, Method>>>()

    /**
     * 取 [method] 的 ORIGIN 调用器；不可用返回 null（调用方退回 [Method.invoke]）。
     *
     * 这里不按 API 版本做判断：框架上 [XposedInterface.getInvoker] 抛异常就记负缓存，
     * 结果与「没有这个能力」相同。
     */
    fun resolve(method: Method): XposedInterface.Invoker<*, Method>? {
        invokers[method]?.let { return it.orElse(null) }
        val resolved = try {
            module.getInvoker(method).setType(XposedInterface.Invoker.Type.ORIGIN)
        } catch (t: Throwable) {
            // 只可能是框架不支持或方法不可调用：退回反射即可，不改变拦截结果
            if (L.isDebug) L.e(TAG, "getInvoker failed for $method, falling back to Method.invoke", t)
            null
        }
        if (invokers.size >= CACHE_LIMIT) invokers.clear()
        invokers[method] = Optional.ofNullable(resolved)
        return resolved
    }

    /**
     * 以 ORIGIN 语义调用 [method]。
     *
     * 异常语义与 [Method.invoke] 保持一致：目标方法抛出的异常照样由调用方处理
     * （各调用点都是 catch Throwable 后 fail-open），所以这里不做包装。
     */
    fun invokeOrigin(method: Method, thisObj: Any?, vararg args: Any?): Any? {
        val invoker = resolve(method) ?: return method.invoke(thisObj, *args)
        return invoker.invoke(thisObj, *args)
    }

    /** 热加载：旧 generation 的 Invoker 属于即将退休的模块实例，必须丢掉。 */
    fun clear() {
        invokers.clear()
    }

    private companion object {
        const val TAG = "InvokerCache"

        /** 需要缓存的内部方法个数是个位数，留足余量；超了整体清空，不做 LRU。 */
        const val CACHE_LIMIT = 128
    }
}
