package me.gm.cleaner.plugin.model

import java.util.Locale

/**
 * 把路径里的不可见 / 易混淆字符替换成可见占位（形如 [U+200B]），**只用于展示**。
 *
 * 保存时永远使用原始字符串：这里不做 trim、不做 Unicode 归一化、不删除任何字符，
 * 否则「看起来一样但字节不同」的路径会被悄悄改写成别的目录，规则就落到别处去了。
 *
 * 会被标记的字符：
 * - 首尾空格，以及紧贴路径分隔符 '/' 的空格（最容易看漏的一类）；
 * - 除普通空格外的所有空白字符：NBSP U+00A0、全角空格 U+3000、窄空格 U+2009、
 *   图空格 U+2007、窄 NBSP U+202F 等（Char.isWhitespace 对 NBSP 返回 false，
 *   必须再用 Character.isSpaceChar 兜住）；
 * - Unicode FORMAT 类字符：零宽空格 U+200B、BOM U+FEFF、LRM/RLM U+200E/U+200F、
 *   RTL override U+202E、方向隔离符 U+2066…U+2069 等；
 * - ISO 控制字符（制表符、换行、U+0000…U+001F、U+007F）。
 *
 * 代理对（emoji 等）不会被拆开标记：它们既不是空白也不是 FORMAT/控制字符。
 */
object FilterPathDisplay {

    /** 返回用于展示的路径；与入参不同即说明含有被标记的字符。 */
    fun revealed(path: String): String = buildString(path.length) {
        path.forEachIndexed { index, char ->
            if (isAmbiguous(path, index, char)) {
                append("[U+")
                // 固定用 Locale.ROOT：某些区域设置会把十六进制数字本地化，破坏可读性
                append(String.format(Locale.ROOT, "%04X", char.code))
                append(']')
            } else {
                append(char)
            }
        }
    }

    /** 路径是否含有会被 [revealed] 标记的字符。 */
    fun hasHiddenCharacters(path: String): Boolean = revealed(path) != path

    private fun isAmbiguous(path: String, index: Int, char: Char): Boolean {
        if (char == ' ') {
            // 边界空格：首尾，或紧贴路径分隔符
            return index == 0 || index == path.lastIndex ||
                    path[index - 1] == '/' || path[index + 1] == '/'
        }
        return char.isWhitespace() || Character.isSpaceChar(char) ||
                Character.getType(char) == Character.FORMAT.toInt() || char.isISOControl()
    }
}
