package app.babymon.tv.core

/**
 * Небольшой разбор JSON без библиотек (в общем коде их нет): объекты → Map, массивы → List,
 * строки → String, числа → Double, true/false → Boolean, null → null. Ошибка формата — исключение.
 */
object MiniJson {
    fun parse(s: String): Any? = P(s).run { val v = value(); ws(); require(i == s.length) { "лишние символы" }; v }

    private class P(val s: String) {
        var i = 0
        fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
        fun value(): Any? {
            ws()
            require(i < s.length) { "конец текста" }
            return when (s[i]) {
                '{' -> obj(); '[' -> arr(); '"' -> str()
                't' -> word("true", true); 'f' -> word("false", false); 'n' -> word("null", null)
                else -> num()
            }
        }
        fun word(w: String, v: Any?): Any? { require(s.startsWith(w, i)) { "ожидалось $w" }; i += w.length; return v }
        fun num(): Double {
            val st = i
            while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++
            return s.substring(st, i).toDouble()
        }
        fun obj(): Map<String, Any?> {
            val m = LinkedHashMap<String, Any?>(); i++; ws()
            if (s[i] == '}') { i++; return m }
            while (true) {
                ws(); val k = str(); ws(); require(s[i] == ':') { "ожидалось :" }; i++
                m[k] = value(); ws()
                when (s[i++]) { ',' -> continue; '}' -> return m; else -> error("ожидалось , или }") }
            }
        }
        fun arr(): List<Any?> {
            val l = ArrayList<Any?>(); i++; ws()
            if (s[i] == ']') { i++; return l }
            while (true) {
                l.add(value()); ws()
                when (s[i++]) { ',' -> continue; ']' -> return l; else -> error("ожидалось , или ]") }
            }
        }
        fun str(): String {
            require(s[i] == '"') { "ожидалась строка" }; i++
            val b = StringBuilder()
            while (true) {
                val c = s[i++]
                when (c) {
                    '"' -> return b.toString()
                    '\\' -> when (val e = s[i++]) {
                        'n' -> b.append('\n'); 't' -> b.append('\t'); 'r' -> b.append('\r'); 'b' -> b.append('\b'); 'f' -> b.append('\u000C')
                        'u' -> { b.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                        else -> b.append(e)
                    }
                    else -> b.append(c)
                }
            }
        }
    }
}
