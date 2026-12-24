package app.oreshkov.delva.internal.lsm

import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

class ByteCacheTest {
    /** Each entry costs its bytes and 96 more. */
    private fun entry(size: Int = 104) = ByteArray(size)

    @Test
    fun `the entry unused for longest goes first, and a read counts as a use`() {
        val cache = ByteCache(600, shardCount = 1)
        val entries = List(4) { entry() }
        for (key in 0..2) cache.put(key.toLong(), entries[key])
        assertSame(entries[0], cache.get(0))
        cache.put(3, entries[3])
        assertNull(cache.get(1), "the fourth entry of 200 bytes takes the place of the one least recently used")
        for (key in listOf(0, 2, 3)) assertSame(entries[key], cache.get(key.toLong()))
    }

    @Test
    fun `an entry put again replaces the bytes it took`() {
        val cache = ByteCache(600, shardCount = 1)
        repeat(100) { cache.put(1, entry(it)) }
        cache.put(2, entry())
        cache.put(3, entry())
        for (key in 1L..3L) assertNotNull(cache.get(key), "all three fit: $key")
        // Grown by one byte, they don't.
        cache.put(3, entry(110))
        assertNull(cache.get(1))
        assertNotNull(cache.get(2))
        assertNotNull(cache.get(3))
    }

    @Test
    fun `an entry larger than its shard isn't kept, and pushes nothing out`() {
        val cache = ByteCache(600, shardCount = 1)
        cache.put(1, entry())
        cache.put(2, entry(505))
        assertNull(cache.get(2))
        assertNotNull(cache.get(1))
        cache.put(3, entry(504))
        assertNotNull(cache.get(3), "one that takes the whole shard is kept")
        assertNull(cache.get(1))
    }

    @Test
    fun `a cache of no bytes keeps nothing`() {
        val cache = ByteCache(0)
        cache.put(1, entry(0))
        assertNull(cache.get(1))
    }
}
