package me.gm.cleaner.plugin.xposed

internal fun isMediaAuthority(authority: String?): Boolean = authority?.split(';')?.any {
    it == "media" || it == "com.android.providers.media.module" ||
        it == "com.google.android.providers.media.module"
} == true

/** 每个 id 对应一个重载。注册抛异常时不保留记录，下一次 attach 可重试。 */
internal class HookRegistry<T : Any> {
    private val handles = mutableMapOf<String, T>()
    private var retired = false

    @Synchronized
    fun install(id: String, register: () -> T): T {
        check(!retired) { "Hook generation retired" }
        return handles.getOrPut(id, register)
    }

    @Synchronized
    fun retire() {
        retired = true
        handles.clear()
    }
}
