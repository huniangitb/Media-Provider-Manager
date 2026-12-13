package me.gm.cleaner.plugin.xposed

import android.content.ContentValues
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal

/** 仅检查拦截器依赖的前缀，保留系统或厂商追加的参数。 */
internal object HookSignatures {
    /**
     * queryInternal(Uri, String[], Bundle, CancellationSignal[, boolean forSelf])
     * 与 QueryHooker 读取的参数下标一致（0=uri, 1=projection, 2=queryArgs, 3=signal）。
     */
    fun isQueryInternalSignature(params: Array<Class<*>>): Boolean =
        params.size >= 4 &&
            params[0] == Uri::class.java &&
            params[1] == Array<String>::class.java &&
            params[2] == Bundle::class.java &&
            params[3] == CancellationSignal::class.java

    /**
     * insertFile：
     * - R+：(?, ?, int match, Uri, Bundle extras, ContentValues, int mediaType) —— 与 InsertHooker 下标一致
     * - Q：(?, int match, Uri, ContentValues, int mediaType[, boolean notify])
     */
    fun isInsertFileSignature(params: Array<Class<*>>, modern: Boolean): Boolean = when {
        modern ->
            params.size >= 7 &&
                params[2] == Int::class.javaPrimitiveType &&
                params[3] == Uri::class.java &&
                params[4] == Bundle::class.java &&
                params[5] == ContentValues::class.java &&
                params[6] == Int::class.javaPrimitiveType

        else ->
            params.size >= 5 &&
                params[1] == Int::class.javaPrimitiveType &&
                params[2] == Uri::class.java &&
                params[3] == ContentValues::class.java &&
                params[4] == Int::class.javaPrimitiveType
    }

    /**
     * call(String method, String arg, Bundle extras)
     * 与 ScanHooker 读取的参数下标一致（0=method, 1=path）；多余参数（如 userId）由 hooker 原样带过。
     */
    fun isScanCallSignature(params: Array<Class<*>>): Boolean =
        params.size >= 3 &&
            params[0] == String::class.java &&
            params[1] == String::class.java &&
            params[2] == Bundle::class.java

    /** deleteInternal：R+ 是 (Uri, Bundle)；Q 是 (Uri, String selection, String[] selectionArgs) */
    fun isDeleteInternalSignature(params: Array<Class<*>>, modern: Boolean): Boolean = when {
        modern ->
            params.size >= 2 && params[0] == Uri::class.java && params[1] == Bundle::class.java

        else ->
            params.size >= 3 && params[0] == Uri::class.java && params[1] == String::class.java &&
                params[2] == Array<String>::class.java
    }
}
