package com.ks.utility.media

/** A small JSON reader for the fixture baselines (tests only; media-core has no JSON dependency). */
object MiniJson {
    fun parse(text: String): Any? = Parser(text).run { value().also { space(); require(at == text.length) { "trailing text at $at" } } }

    private class Parser(val s: String) {
        var at = 0

        fun space() { while (at < s.length && s[at].isWhitespace()) at++ }

        fun value(): Any? {
            space()
            return when (val c = s[at]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> str()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> if (c == '-' || c.isDigit()) num() else error("unexpected '$c' at $at")
            }
        }

        fun literal(word: String, v: Any?): Any? {
            require(s.startsWith(word, at)) { "bad literal at $at" }
            at += word.length
            return v
        }

        fun obj(): Map<String, Any?> {
            val out = LinkedHashMap<String, Any?>()
            at++
            space()
            if (s[at] == '}') { at++; return out }
            while (true) {
                space()
                val key = str()
                space(); require(s[at] == ':'); at++
                out[key] = value()
                space()
                if (s[at] == ',') { at++; continue }
                require(s[at] == '}') { "expected } at $at" }; at++
                return out
            }
        }

        fun arr(): List<Any?> {
            val out = mutableListOf<Any?>()
            at++
            space()
            if (s[at] == ']') { at++; return out }
            while (true) {
                out += value()
                space()
                if (s[at] == ',') { at++; continue }
                require(s[at] == ']') { "expected ] at $at" }; at++
                return out
            }
        }

        fun str(): String {
            require(s[at] == '"') { "expected string at $at" }
            at++
            val b = StringBuilder()
            while (true) {
                val c = s[at++]
                when (c) {
                    '"' -> return b.toString()
                    '\\' -> when (val e = s[at++]) {
                        'n' -> b.append('\n'); 't' -> b.append('\t'); 'r' -> b.append('\r')
                        'b' -> b.append('\b'); 'f' -> b.append('\u000C')
                        'u' -> { b.append(s.substring(at, at + 4).toInt(16).toChar()); at += 4 }
                        else -> b.append(e)
                    }
                    else -> b.append(c)
                }
            }
        }

        fun num(): Number {
            val start = at
            while (at < s.length && (s[at].isDigit() || s[at] in "+-.eE")) at++
            val t = s.substring(start, at)
            return if (t.any { it in ".eE" }) t.toDouble() else t.toLong()
        }
    }
}
