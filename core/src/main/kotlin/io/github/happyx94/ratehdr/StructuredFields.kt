package io.github.happyx94.ratehdr

// A minimal parser for RFC 9651 structured field Lists, enough for the RateLimit and
// RateLimit-Policy fields. Inner lists are rejected; byte sequences are kept as their base64 text.
// https://www.rfc-editor.org/rfc/rfc9651#section-4.2

internal object StructuredFields {
    /** [value] is the Token or String of a list member; [quota] the Integer of a draft 06 member. */
    class Item(val value: String, val params: Map<String, Bare>, val quota: Long = 0) {
        fun intParam(k: String): Long? {
            val p = params[k] ?: return null
            return if (p.kind == 'i' && p.i >= 0) p.i else null
        }

        fun strParam(k: String): String? {
            val p = params[k] ?: return null
            return if (p.kind == 's' || p.kind == 't') p.s else null
        }
    }

    /** kind: 'i' integer, 'd' decimal, 's' string, 't' token, 'b' bytes, '?' boolean. */
    class Bare(val kind: Char, val i: Long = 0, val s: String = "")

    private class Malformed : Exception() {
        override fun fillInStackTrace(): Throwable = this
    }

    /**
     * Returns null when the field is malformed; per the draft the whole field is then ignored.
     * With [integerItems], members must be non-negative Integers (the draft 06 RateLimit-Policy)
     * instead of Tokens or Strings.
     */
    fun parseList(s: String, integerItems: Boolean = false): List<Item>? = try {
        P(s, integerItems).list()
    } catch (ignored: Malformed) {
        null
    }

    private class P(val s: String, val integerItems: Boolean) {
        var i = 0

        fun fail(): Nothing = throw Malformed()

        fun list(): List<Item> {
            skipSP()
            val out = ArrayList<Item>()
            while (i < s.length) {
                out.add(item())
                skipOWS()
                if (i >= s.length) return out
                if (s[i] != ',') fail()
                i++
                skipOWS()
                if (i >= s.length) fail() // trailing comma
            }
            return out
        }

        fun skipSP() {
            while (i < s.length && s[i] == ' ') i++
        }

        fun skipOWS() {
            while (i < s.length && (s[i] == ' ' || s[i] == '\t')) i++
        }

        fun item(): Item {
            val b = bare()
            // Draft 12 only allows Tokens or Strings as list members; the draft 06
            // RateLimit-Policy is a list of non-negative Integers.
            if (integerItems) {
                if (b.kind != 'i' || b.i < 0) fail()
            } else if (b.kind != 's' && b.kind != 't') {
                fail()
            }
            var params: MutableMap<String, Bare>? = null
            while (i < s.length && s[i] == ';') {
                i++
                skipSP()
                val k = key()
                var v = Bare('?', 1)
                if (i < s.length && s[i] == '=') {
                    i++
                    v = bare()
                }
                if (params == null) params = HashMap()
                params[k] = v // last one wins, per RFC 9651
            }
            return Item(b.s, params ?: emptyMap(), b.i)
        }

        fun key(): String {
            val start = i
            if (i >= s.length) fail()
            val c = s[i]
            if (c !in 'a'..'z' && c != '*') fail()
            i++
            while (i < s.length) {
                val d = s[i]
                if (d in 'a'..'z' || d in '0'..'9' || d == '_' || d == '-' || d == '.' || d == '*') i++ else break
            }
            return s.substring(start, i)
        }

        fun bare(): Bare {
            if (i >= s.length) fail()
            val c = s[i]
            return when {
                c == '-' || c in '0'..'9' -> number()
                c == '"' -> str()
                c == '*' || c in 'A'..'Z' || c in 'a'..'z' -> token()
                c == ':' -> bytes()
                c == '?' -> {
                    if (i + 1 < s.length && (s[i + 1] == '0' || s[i + 1] == '1')) {
                        val v = (s[i + 1] - '0').toLong()
                        i += 2
                        Bare('?', v)
                    } else {
                        fail()
                    }
                }
                else -> fail()
            }
        }

        fun number(): Bare {
            val start = i
            if (s[i] == '-') i++
            var digits = 0
            var dot = -1
            while (i < s.length) {
                val c = s[i]
                if (c in '0'..'9') {
                    digits++
                    i++
                    continue
                }
                if (c == '.' && dot < 0) {
                    dot = digits
                    i++
                    continue
                }
                break
            }
            val num = s.substring(start, i)
            if (digits == 0) fail()
            if (dot < 0) {
                if (digits > 15) fail()
                return Bare('i', num.toLongOrNull() ?: fail())
            }
            if (dot == 0 || dot > 12 || digits - dot == 0 || digits - dot > 3) fail()
            return Bare('d', s = num)
        }

        fun str(): Bare {
            i++ // opening quote
            val b = StringBuilder()
            while (i < s.length) {
                val c = s[i++]
                when {
                    c == '\\' -> {
                        if (i >= s.length) fail()
                        val n = s[i]
                        if (n != '"' && n != '\\') fail()
                        b.append(n)
                        i++
                    }
                    c == '"' -> return Bare('s', s = b.toString())
                    c.code < 0x20 || c.code > 0x7e -> fail()
                    else -> b.append(c)
                }
            }
            fail()
        }

        fun token(): Bare {
            val start = i
            i++
            while (i < s.length && isTChar(s[i])) i++
            return Bare('t', s = s.substring(start, i))
        }

        fun isTChar(c: Char): Boolean =
            c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "!#$%&'*+-.^_`|~:/"

        fun bytes(): Bare {
            i++
            val start = i
            while (i < s.length && s[i] != ':') {
                val c = s[i]
                if (!(c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '+' || c == '/' || c == '=')) fail()
                i++
            }
            if (i >= s.length) fail()
            val v = s.substring(start, i)
            i++
            return Bare('b', s = v)
        }
    }
}
