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

package me.gm.cleaner.plugin.ui.module

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 远程连接的代际计数。
 *
 * 服务端按连接登记观察者：同一个连接上重复登记只是覆盖同一条，换一个连接则不共享。
 * 所以这里只回答一个问题——手上这个连接还是不是上一代那个，界面据此决定要不要重新登记。
 */
internal class ConnectionGeneration {
    private val state = MutableStateFlow(0L)
    private var tracked: Any? = null

    /** 当前代际，从 0 起，每次换代加一。 */
    val generation: StateFlow<Long> = state.asStateFlow()

    /**
     * 记录一次成功拿到的连接。
     *
     * 取不到连接时传 null，不推进代际：那只是这次没拿到，不代表旧连接已经作废。
     *
     * @return 是否推进了代际
     */
    @Synchronized
    fun connected(candidate: Any?): Boolean {
        if (candidate == null || candidate === tracked) return false
        tracked = candidate
        state.value += 1
        return true
    }

    /**
     * 记录已知连接失效，同样推进代际。
     *
     * 连接已经断了，之后即便重新拿到同一个对象，旧登记也已随旧服务一起消失，
     * 观察者必须重新登记一次。
     */
    @Synchronized
    fun disconnected() {
        tracked = null
        state.value += 1
    }
}
