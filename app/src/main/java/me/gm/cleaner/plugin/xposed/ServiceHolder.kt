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

import android.content.Context

/**
 * 惰性持有本进程的 [ManagerService]。
 *
 * 为什么必须惰性：libxposed 的热加载在**新的模块 classloader** 里运行新代码，旧 generation 的
 * 实例（包括 ManagerService）与新代码里的同名类不是同一个 Class，跨 generation 传递会直接
 * ClassCastException。所以新代码只能自己重建服务。
 *
 * 而重建依赖的 Context 只有拦截发生时才有：ContentProvider.attachInfo 不会在热加载后重放，
 * 只能从被拦截方法的 thisObject（MediaProvider 就是 ContentProvider）上取 getContext()。
 *
 * 首次拦截时创建，之后命中即取；[shutdown] 负责在热加载/进程退出前把旧实例的线程与文件句柄退休。
 */
class ServiceHolder(private val factory: (Context) -> ManagerService) {

    @Volatile
    private var instance: ManagerService? = null
    private var retired = false
    private var starting = false

    /** 已经建好的服务（可能为 null）；热加载前用它来退休旧实例 */
    fun current(): ManagerService? = instance

    /**
     * 取服务。
     *
     * [context] 由调用方给出：attachInfo 阶段 provider.context 还没赋值，只能用 attachInfo 的入参；
     * 业务拦截阶段可以用 provider 自己的 Context。拿不到就抛异常，由调用方 fail-open。
     */
    fun get(context: Context?): ManagerService {
        instance?.let { return it }
        synchronized(this) {
            instance?.let { return it }
            check(!retired) { "Service generation retired" }
            check(!starting) { "Recursive service startup" }
            val available = context ?: throw IllegalStateException("context is unavailable")
            starting = true
            try {
                return factory(available).also { instance = it }
            } finally {
                starting = false
            }
        }
    }

    /** 热加载 / 进程退出：停掉服务持有的后台线程、文件句柄与 binder 回调 */
    fun shutdown() {
        val service = synchronized(this) {
            retired = true
            instance.also { instance = null }
        } ?: return
        runCatching { service.close() }
            .onFailure { android.util.Log.e("MPM", "ServiceHolder: failed to close service", it) }
    }
}
