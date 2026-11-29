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
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * [InvokerCache] 的 JVM 单测：不需要 Android 设备或真实框架，
 * 用 [Proxy] 假装出一个 [XposedInterface]。
 */
class InvokerCacheTest {

    private class Sample {
        fun one(): String = "original-1"

        fun two(arg: Any?): String = "original-2:" + arg
    }

    /** 假 Invoker：记录 setType / invoke，invoke 直接调目标方法以验证参数透传。 */
    private class FakeInvoker(private val target: Method) :
        XposedInterface.Invoker<FakeInvoker, Method> {
        var type: XposedInterface.Invoker.Type? = null
        var invokes = 0
        var lastThis: Any? = null
        var lastArgs: List<Any?> = emptyList()

        override fun setType(type: XposedInterface.Invoker.Type): FakeInvoker {
            this.type = type
            return this
        }

        override fun invoke(thisObject: Any?, vararg args: Any?): Any? {
            invokes++
            lastThis = thisObject
            lastArgs = args.toList()
            return target.invoke(thisObject, *args)
        }

        override fun invokeSpecial(thisObject: Any, vararg args: Any): Any =
            invoke(thisObject, *args) as Any
    }

    /** 假模块：getInvoker 返回 [FakeInvoker]；fail = true 时模拟框架不支持。 */
    private class FakeModule : InvocationHandler {
        var getInvokerCalls = 0
        var fail = false
        var lastInvoker: FakeInvoker? = null

        override fun invoke(proxy: Any?, method: Method, args: Array<out Any?>?): Any? =
            when (method.name) {
                "getInvoker" -> {
                    getInvokerCalls++
                    if (fail) throw UnsupportedOperationException("getInvoker unsupported")
                    FakeInvoker(args!![0] as Method).also { lastInvoker = it }
                }

                "getApiVersion" -> XposedInterface.API_102
                "toString" -> "FakeModule"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.getOrNull(0)
                else -> null
            }

        fun asXposedInterface(): XposedInterface = Proxy.newProxyInstance(
            XposedInterface::class.java.classLoader,
            arrayOf(XposedInterface::class.java),
            this,
        ) as XposedInterface
    }

    @Test
    fun resolvesOriginInvokerOnceAndForwardsArguments() {
        val module = FakeModule()
        val cache = InvokerCache(module.asXposedInterface())
        val sample = Sample()
        val target = Sample::class.java.getDeclaredMethod("two", Any::class.java)

        assertEquals("original-2:x", cache.invokeOrigin(target, sample, "x"))
        assertEquals("original-2:y", cache.invokeOrigin(target, sample, "y"))

        // 解析只做一次，之后都命中缓存
        assertEquals(1, module.getInvokerCalls)
        val invoker = module.lastInvoker!!
        // ORIGIN：只调原始方法，不重入 hook 链
        assertSame(XposedInterface.Invoker.Type.ORIGIN, invoker.type)
        assertEquals(2, invoker.invokes)
        assertSame(sample, invoker.lastThis)
        assertEquals(listOf<Any?>("y"), invoker.lastArgs)
    }

    @Test
    fun failingGetInvokerFallsBackToReflectionAndCachesNegative() {
        val module = FakeModule().apply { fail = true }
        val cache = InvokerCache(module.asXposedInterface())
        val sample = Sample()
        val target = Sample::class.java.getDeclaredMethod("one")

        assertEquals("original-1", cache.invokeOrigin(target, sample))
        assertEquals("original-1", cache.invokeOrigin(target, sample))

        // 失败也缓存：热路径不会每次都重试 getInvoker
        assertEquals(1, module.getInvokerCalls)
    }

    @Test
    fun clearForgetsResolvedInvokers() {
        val module = FakeModule()
        val cache = InvokerCache(module.asXposedInterface())
        val sample = Sample()
        val target = Sample::class.java.getDeclaredMethod("one")

        cache.invokeOrigin(target, sample)
        cache.clear()
        cache.invokeOrigin(target, sample)

        assertEquals(2, module.getInvokerCalls)
    }
}
