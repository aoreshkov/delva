package app.oreshkov.delva

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** Options keep what they were made with, whatever becomes of the sets and numbers they were made from. */
class OptionCopiesTest {
    @Test
    fun `changing a set afterwards changes no option made with it`() {
        val keys = mutableSetOf("a")
        val paths = mutableSetOf("$.a")
        val included = CreationOptions(indexedKeys = keys)
        val excluded = CreationOptions(excludedKeys = keys)
        val compare = CompareOptions(ignoreKeys = keys, ignorePaths = paths)
        val diff = DiffOptions(ignoreKeys = keys, ignorePaths = paths)
        val hash = included.hashCode()
        keys += "b"
        paths += "$.b"
        assertEquals(setOf("a"), included.indexedKeys)
        assertEquals(setOf("a"), excluded.excludedKeys)
        assertEquals(hash, included.hashCode())
        assertEquals(CreationOptions(indexedKeys = setOf("a")), included)
        for (options in listOf(compare.ignoreKeys to compare.ignorePaths, diff.ignoreKeys to diff.ignorePaths)) {
            assertEquals(setOf("a") to setOf("$.a"), options)
        }
    }

    @Test
    fun `numbers are equal query values when they are equal numbers`() {
        assertEquals(JsonQueryValue.Num("1".toBigDecimal()), JsonQueryValue.Num("1.00".toBigDecimal()))
        assertEquals(JsonQueryValue.Num("1".toBigDecimal()).hashCode(), JsonQueryValue.Num("1.00".toBigDecimal()).hashCode())
        assertEquals(JsonQueryValue.Num("0".toBigDecimal()).hashCode(), JsonQueryValue.Num("0E+9".toBigDecimal()).hashCode())
        assertEquals(KeyValueQuery("k", JsonQueryValue.Num("1E+2".toBigDecimal())), KeyValueQuery("k", JsonQueryValue.Num(100)))
        assertNotEquals(JsonQueryValue.Num("1".toBigDecimal()), JsonQueryValue.Num("1.01".toBigDecimal()))
    }
}
