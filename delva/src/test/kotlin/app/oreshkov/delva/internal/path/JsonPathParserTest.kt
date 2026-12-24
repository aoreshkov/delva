package app.oreshkov.delva.internal.path

import app.oreshkov.delva.DocumentFilter
import app.oreshkov.delva.InvalidJsonPathException
import app.oreshkov.delva.JsonPath
import app.oreshkov.delva.QueryLimitException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.regex.Pattern
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

/** The RFC 9535 parser and type checker, and the I-Regexp translation; the compliance suite is in JsonPathSelectTest. */
class JsonPathParserTest {
    private fun message(text: String) = assertFailsWith<IllegalArgumentException>(text) { JsonPath.compile(text) }.message!!

    @Test
    fun `segments and selectors parse into the tree`() {
        val q = JsonPathParser.parse("$.a..b[0, -1, 1:5:2, ::-1, *, 'c', ?@.d]").tree
        assertEquals(3, q.segments.size)
        assertFalse(q.segments[1].selectors.isEmpty())
        assertTrue(q.segments[1].descendant)
        val selectors = q.segments[2].selectors
        assertEquals(listOf(0L, -1L), selectors.take(2).map { (it as Selector.Index).index })
        val slice = selectors[2] as Selector.Slice
        assertEquals(Triple(1L, 5L, 2L), Triple(slice.start, slice.end, slice.step))
        val reverse = selectors[3] as Selector.Slice
        assertEquals(Triple(null, null, -1L), Triple(reverse.start, reverse.end, reverse.step))
        assertEquals(Selector.Wildcard, selectors[4])
        assertEquals("c", (selectors[5] as Selector.Name).key)
        assertIs<LogicalExpr.Exists>((selectors[6] as Selector.Filter).expr)
    }

    @Test
    fun `singular queries are exactly the RFC's, blank space inside brackets included`() {
        fun singular(text: String) = ((JsonPathParser.parse("$[?$text == 1]").tree.segments[0].selectors[0] as Selector.Filter).expr as LogicalExpr.Comparison).left
        assertIs<ValueExpr.Query>(singular("@.a['b'][0][-1]"))
        assertIs<ValueExpr.Query>(singular("$ .a [0]"))
        assertTrue("singular" in message("$[?@[ 'a' ] == 1]"))
        assertTrue("singular" in message("$[?@.* == 1]"))
        assertTrue("singular" in message("$[?@..a == 1]"))
        assertTrue("singular" in message("$[?@[0,1] == 1]"))
        assertTrue("singular" in message("$[?length(@.*) == 1]") || "argument" in message("$[?length(@.*) == 1]"))
    }

    @Test
    fun `function types are checked`() {
        JsonPath.compile("$[?length(@) > 1]")
        JsonPath.compile("$[?count(@..*) == 2]")
        JsonPath.compile("$[?value(@..a) == 'x']")
        JsonPath.compile("$[?match(@.a, 'a.*') && search(@.b, \$.p)]")
        assertTrue("can't be a test" in message("$[?length(@)]"))
        assertTrue("can't be compared" in message("$[?match(@, 'a') == true]"))
        assertTrue("must be a query" in message("$[?count(1) == 1]"))
        assertTrue("unknown function" in message("$[?foo(@)]"))
        assertTrue("argument" in message("$[?length(@, @)]"))
        assertTrue("argument" in message("$[?length()]"))
        assertTrue("literal alone" in message("$[?1]"))
        message("$[?length (@) == 1]")
        message("$[?!@.a == 1]")
        message("$[?(@.a) == 1]")
    }

    @Test
    fun `errors name the offset`() {
        assertEquals("invalid JSONPath query at 4: expected ',' or ']': \$[0 1]", message("$[0 1]"))
        assertEquals("invalid JSONPath query at 1: trailing whitespace: \$ ", message("$ "))
        assertEquals("invalid JSONPath query at 2: an integer has no leading zeros: \$[01]", message("$[01]"))
        assertEquals("invalid JSONPath query at 2: invalid integer (-0 or a leading zero): \$[-0]", message("$[-0]"))
        assertTrue(message("$[9007199254740992]").startsWith("invalid JSONPath query at 2: an integer is at most"))
        assertTrue(message("$[?@ == 1e2147483648]").contains("exponent is out of range"))
    }

    @Test
    fun `the security limits are enforced when compiling`() {
        // One long name, so that no other limit applies.
        assertTrue("characters" in message("$." + "a".repeat(JsonPathParser.MAX_LENGTH - 1)))
        JsonPath.compile("$." + "a".repeat(JsonPathParser.MAX_LENGTH - 2))
        // The filter is one level, each pair of parentheses another.
        fun nested(parens: Int) = "$[?" + "(".repeat(parens) + "@" + ")".repeat(parens) + "]"
        assertTrue("nest" in message(nested(JsonPathParser.MAX_NESTING)))
        JsonPath.compile(nested(JsonPathParser.MAX_NESTING - 1))
        assertTrue("selectors" in message("$[" + (0..JsonPathParser.MAX_SELECTORS).joinToString(",") + "]"))
    }

    @Test
    fun `a document filter is a logical expression on its own`() {
        fun filterMessage(text: String) = assertFailsWith<InvalidJsonPathException>(text) { DocumentFilter.compile(text) }
        assertIs<LogicalExpr.And>(JsonPathParser.parseFilter(" @.a == 1 && \$.b[?@.c] \n").tree)
        assertIs<LogicalExpr.Exists>(JsonPathParser.parseFilter("$.a").tree)
        assertIs<LogicalExpr.Not>(JsonPathParser.parseFilter("!(@.a == 1 || match(@.b, 'x.*'))").tree)
        assertEquals(6, filterMessage("@.a ==").offset)
        assertEquals(9, filterMessage("@.a == 1 )").offset)
        assertEquals(0, filterMessage("").offset)
        assertEquals(0, filterMessage("1").offset)
        assertTrue("singular" in filterMessage("@.* == 1").reason)
        assertTrue("can't be a test" in filterMessage("length(@)").reason)
        assertEquals("@.a ==", filterMessage("@.a ==").text)
        // The filter is one level of nesting, as the selector it stands for would be.
        fun nested(parens: Int) = "(".repeat(parens) + "@" + ")".repeat(parens)
        assertTrue("nest" in filterMessage(nested(JsonPathParser.MAX_NESTING)).reason)
        DocumentFilter.compile(nested(JsonPathParser.MAX_NESTING - 1))
        assertTrue("characters" in filterMessage("@.a".repeat(JsonPathParser.MAX_LENGTH)).reason)
    }

    @Test
    fun `queries are equal by their text`() {
        assertEquals(JsonPath.compile("$.a"), JsonPath.compile("$.a"))
        assertEquals("$ .a", JsonPath.compile("$ .a").toString())
        assertFalse(JsonPath.compile("$.a") == JsonPath.compile("$['a']"))
    }

    private fun valid(re: String): IRegexp.Compiled = assertIs<IRegexp.Compiled>(IRegexp.compile(re), re)

    private fun invalid(re: String): IRegexp.Invalid = assertIs<IRegexp.Invalid>(IRegexp.compile(re), re)

    @Test
    fun `I-Regexp is checked and translated`() {
        fun matches(re: String, s: String) = valid(re).matches(s)
        assertTrue(matches("a.c", "abc"))
        assertFalse(matches("a.c", "a\nc"))
        assertFalse(matches("a.c", "a\rc"))
        assertTrue(matches("[a-c]+\\p{Lu}", "abcX"))
        assertTrue(matches("\\P{L}+", "12"))
        assertTrue(matches("[^\\n]{2,3}", "ab"))
        assertTrue(matches("(ab|cd)*", "abcdab"))
        assertTrue(matches("[-a]", "-"))
        assertTrue(matches("[a-]", "-"))
        assertTrue(matches("\\.\\*\\{\\}\\|", ".*{}|"))
        assertTrue(matches("[&]", "&"))
        assertTrue(matches("😀.", "😀😀"))
        assertTrue(valid("b").find("abc"))
        assertFalse(valid("b$").find("ab\n"))
        assertTrue(matches("a{2}b{1,}c{0,1}", "aabbc"))
        assertTrue(matches("[a-a]", "a"))
        for (re in listOf("(", ")", "a**", "*", "a{", "a{1,2", "[", "[]", "[a", "\\d", "\\w", "\\1", "(?:a)", "a{2,1}", "\\p{Xx}", "[a-\\p{L}]", "a|*", "]", "}", "[z-a]")) {
            invalid(re)
        }
    }

    @Test
    fun `an invalid pattern says what is wrong, and where`() {
        fun assertInvalid(re: String, index: Int, reason: String) {
            val invalid = invalid(re)
            assertEquals(index, invalid.index, "index of the problem in '$re'")
            assertContains(invalid.reason, reason, message = "reason for '$re'")
        }
        assertInvalid("(?i)dracula", 0, "(?i) is an inline flag, which I-Regexp doesn't have; to match either case, list both in a class, as in [Dd]")
        assertInvalid("x(?-s:y)", 1, "(?-s: is an inline flag")
        assertInvalid("(?m)", 0, "inline flag, which I-Regexp doesn't have")
        assertInvalid("a(?=b)", 1, "(?= is lookahead")
        assertInvalid("(?!b)", 0, "(?! is lookahead")
        assertInvalid("(?<=b)a", 0, "(?<= is lookbehind")
        assertInvalid("(?<!b)a", 0, "(?<! is lookbehind")
        assertInvalid("(?<n>a)", 0, "(?< names a group")
        assertInvalid("(?P<n>a)", 0, "(?P names a group")
        assertInvalid("(?:a)", 0, "(?: makes a group non-capturing")
        assertInvalid("(?>a)", 0, "(?> is an atomic group")
        assertInvalid("(?", 0, "'?' has nothing before it to repeat")
        assertInvalid("ab\\d", 2, "\\d isn't an I-Regexp escape; for a digit, use [0-9] or \\p{Nd}")
        assertInvalid("\\D", 0, "[^0-9]")
        assertInvalid("\\w", 0, "word character")
        assertInvalid("\\W", 0, "[^A-Za-z0-9_]")
        assertInvalid("\\s", 0, "blank space")
        assertInvalid("\\S", 0, "other than blank space")
        assertInvalid("\\bx", 0, "no word boundaries")
        assertInvalid("\\Ax", 0, "'^' and '$' anchor")
        assertInvalid("\\u00e9", 0, "write the character itself")
        assertInvalid("(a)\\1", 3, "backreference")
        assertInvalid("\\q", 0, "\\q isn't an I-Regexp escape")
        assertInvalid("a\\", 1, "ends in a '\\'")
        assertInvalid("\\p{IsLatin}", 0, "\\p{IsLatin} names no Unicode general category")
        assertInvalid("\\P{Lu", 0, "\\P{ has no '}'")
        assertInvalid("\\pL", 0, "\\p is followed by a category in braces")
        assertInvalid("a**", 2, "a quantifier can't follow another")
        assertInvalid("a*?", 2, "no lazy (*?) or possessive (*+) quantifiers")
        assertInvalid("a{2}+", 4, "a quantifier can't follow another")
        assertInvalid("*a", 0, "'*' has nothing before it to repeat; a literal '*' is written \\*")
        assertInvalid("a|+", 2, "'+' has nothing before it")
        assertInvalid("(?)", 0, "'?' has nothing before it")
        assertInvalid("{2}", 0, "'{' has nothing before it")
        assertInvalid("a{", 1, "a repetition is {n}, {n,} or {n,m}")
        assertInvalid("a{,3}", 1, "a repetition is {n}, {n,} or {n,m}")
        assertInvalid("a{1,2", 1, "the repetition has no '}'")
        assertInvalid("a{5,2}", 1, "the repetition {5,2} has its minimum above its maximum")
        assertInvalid("a{1234567890}", 2, "at most 9 digits")
        assertInvalid("a(b", 1, "the group has no ')'")
        assertInvalid("ab)", 2, "')' closes no group")
        assertInvalid("x[ab", 1, "the class has no ']'")
        assertInvalid("x[a-", 1, "the class has no ']'")
        assertInvalid("[]a]", 1, "a class has at least one character")
        assertInvalid("[a-b-c]", 4, "a '-' that isn't first or last in a class")
        assertInvalid("[a-\\p{L}]", 3, "a range ends at a character, not at a category")
        assertInvalid("[z-a]", 1, "the range z-a runs backwards")
        assertInvalid("[\\t-\\n]x[c-b]", 9, "the range c-b runs backwards")
        assertInvalid("[[]", 1, "a literal '[' in a class is written \\[")
        assertInvalid("a]", 1, "a literal ']' is written \\]")
        assertInvalid("}", 0, "a literal '}' is written \\}")
        assertInvalid("a\uD800", 1, "an unpaired surrogate")
        assertInvalid("[\uDC00]", 1, "an unpaired surrogate")
        // A paired surrogate is one character, in a class and outside one.
        assertTrue(valid("[😀-😂]+").matches("😁😀"))
    }

    @Test
    fun `a regular expression that backtracks too much fails the query`() {
        // Recent JDKs memoize `(a+)+b`; a bounded repetition of `.*` still backtracks exponentially.
        val evil = valid("(.*a){12}b")
        assertFailsWith<QueryLimitException> { evil.matches("a".repeat(30) + "c") }
    }

    @Test
    fun `a repetition of a group that can match nothing finishes`() {
        // The JDK runs a repetition's minimum count without checking that an iteration read anything, so a group that
        // matches the empty string, repeated a fixed number of times, could spin without reading a character.
        val watchdog = Executors.newSingleThreadExecutor { r -> Thread(r, "iregexp-watchdog").apply { isDaemon = true } }
        try {
            val hostile = listOf(
                "((){999999999}){999999999}", "(a?){999999999}", "(|a){999999999}", "(()*){99999,}", "(^){999999999}",
                "($|a){999999999}b", "((a?){999999999})+", "((a|b?)(c*)){999999999}x", "(a{0,9}){999999999}",
                // Ways to match nothing, which multiply with each copy.
                "(^|^)".repeat(40) + "c", "(|)".repeat(40) + "c", "(a?|b?)".repeat(40) + "c", "(^?|a)".repeat(40) + "c", "^?".repeat(40) + "c",
                "($|$)".repeat(40) + "c", "$?".repeat(40) + "c", "^*".repeat(40) + "c",
            )
            for (re in hostile) {
                val pattern = valid(re)
                for (subject in listOf("", "a".repeat(1024), "b".repeat(1024))) {
                    val future = watchdog.submit<Unit> {
                        for (match in listOf(pattern::matches, pattern::find)) {
                            try {
                                match(subject)
                            } catch (_: QueryLimitException) {
                                // Refused after a bounded number of steps.
                            }
                        }
                    }
                    try {
                        future.get(10, TimeUnit.SECONDS)
                    } catch (e: TimeoutException) {
                        fail("'$re' on ${subject.length} chars didn't finish within 10 s", e)
                    }
                }
            }
        } finally {
            watchdog.shutdownNow()
        }
    }

    @Test
    fun `a repetition of a group that can match nothing matches what the repetition written out matches`() {
        // Each I-Regexp pattern with a Java pattern that writes its repetition out, one copy of the group per
        // iteration, which the JDK backtracks through. A repetition the JDK runs a fixed number of times it doesn't
        // backtrack into: before, (^a?){2} didn't match "a", though its first iteration can match nothing.
        val pairs = listOf(
            "(a?){3}" to "(?:a?)(?:a?)(?:a?)", "(a?){2,4}" to "(?:a?)(?:a?)(?:(?:a?)(?:a?)?)?", "(a?){2,}" to "(?:a?)(?:a?)(?:a?)*",
            "(|ab){3}" to "(?:|ab)(?:|ab)(?:|ab)", "((b*)(a?)){2,3}c" to "(?:b*a?)(?:b*a?)(?:b*a?)?c",
            "(a*b*){3}" to "(?:a*b*)(?:a*b*)(?:a*b*)", "(^a?){2}" to "(?:^a?)(?:^a?)", "(a?$){2}" to "(?:a?\\z)(?:a?\\z)",
            "(a?)+" to "(?:a?)(?:a?)*", "(a{0,1}){1}b" to "(?:a?)b", "(ab|){2}a" to "(?:ab|)(?:ab|)a",
            "(a|ab|){2}c" to "(?:a|ab|)(?:a|ab|)c", "(a?b?){2}ab" to "(?:a?b?)(?:a?b?)ab",
            "^?a" to "(?:^)?a", "a$?b?" to "a(?:\\z)?b?", "(^|a)b" to "(?:^|a)b", "(|b)$" to "(?:|b)\\z", "^*(a|)$+" to "(?:^)*(?:a|)(?:\\z)+",
            "" to "", "a|" to "a|", "^$" to "^\\z",
        )
        val subjects = (0..6).flatMap { n -> (0 until (1 shl (n * 2)).coerceAtMost(4096)).map { bits -> subject(n, bits) } }.distinct()
        for ((re, java) in pairs) {
            val ours = valid(re)
            val reference = Pattern.compile(java)
            for (s in subjects) {
                assertEquals(reference.matcher(s).matches(), ours.matches(s), "'$re' matches '$s'")
                assertEquals(reference.matcher(s).find(), ours.find(s), "'$re' finds in '$s'")
            }
        }
    }

    /** The string of [n] letters from `abc` that the base-4 digits of [bits] spell, skipping digit 3. */
    private fun subject(n: Int, bits: Int): String = buildString {
        for (k in 0 until n) {
            val digit = (bits shr (2 * k)) and 3
            if (digit < 3) append("abc"[digit])
        }
    }

    @Test
    fun `groups nest at most MAX_GROUP_DEPTH deep, and deeper patterns aren't valid`() {
        fun nested(depth: Int) = "(".repeat(depth) + "a" + ")".repeat(depth)
        assertTrue(valid(nested(IRegexp.MAX_GROUP_DEPTH)).matches("a"))
        val deeper = invalid(nested(IRegexp.MAX_GROUP_DEPTH + 1))
        assertEquals(IRegexp.MAX_GROUP_DEPTH, deeper.index)
        assertEquals("groups nest at most ${IRegexp.MAX_GROUP_DEPTH} deep", deeper.reason)
        invalid(nested(32_000))
        invalid("(".repeat(32_000))
    }

    @Test
    fun `a match that runs out of stack fails the query, not the thread`() {
        // The JDK's matcher recurses once per repetition of a group.
        val pattern = valid("(a|b)*")
        val subject = "ab".repeat(500_000)
        assertContains(assertFailsWith<QueryLimitException> { pattern.matches(subject) }.message!!, "stack")
        assertContains(assertFailsWith<QueryLimitException> { valid("(a|b)*c").find(subject) }.message!!, "stack")
    }
}
