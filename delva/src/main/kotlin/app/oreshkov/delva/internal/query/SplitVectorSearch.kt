package app.oreshkov.delva.internal.query

import app.oreshkov.delva.internal.io.uninterruptibly
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

/**
 * One vector search split into docId ranges that are searched at once, each on a virtual thread of its own but the
 * last, which runs on the calling thread. Their hits are merged into the [k] nearest by distance and then docId, a total
 * order, so the result is the one the search over every range at once gives, hit for hit and in the same order.
 *
 * A failure in one range stops the others at their next checkpoint, and is thrown once every range has stopped: they
 * all read the caller's view, which must stay pinned until the last of them is done.
 */
internal class SplitVectorSearch(private val k: Int) {
    /** Vectors compared with the query in every range, for tests. */
    var compared: Long = 0
        private set

    /** Documents whose filter was tested in every range, for tests. */
    var filterTests: Long = 0
        private set

    /**
     * Searches [ranges] ranges, [open] giving the search of each with the checkpoint it must run, and returns the hits
     * nearest first. The checkpoint runs [checkpoint] too, on whichever thread the range runs on.
     */
    fun run(ranges: Int, checkpoint: () -> Unit, open: (range: Int, checkpoint: () -> Unit) -> VectorSearch): TopK {
        require(ranges >= 1)
        val failure = AtomicReference<Throwable>()
        val stopping: () -> Unit = {
            if (failure.get() != null) throw Stopped()
            checkpoint()
        }
        val tops = arrayOfNulls<TopK>(ranges)
        val counts = LongArray(2 * ranges)
        fun search(range: Int) {
            try {
                val search = open(range, stopping)
                tops[range] = search.run(sorted = false)
                counts[2 * range] = search.compared
                counts[2 * range + 1] = search.filterTests
            } catch (t: Throwable) {
                if (!failure.compareAndSet(null, t) && t !is Stopped) failure.get().addSuppressed(t)
            }
        }
        val done = CountDownLatch(ranges - 1)
        var started = 0
        try {
            while (started < ranges - 1) {
                val range = started
                Thread.ofVirtual().name("delva-vector-search").start {
                    try {
                        search(range)
                    } finally {
                        done.countDown()
                    }
                }
                started++
            }
            search(ranges - 1)
        } catch (t: Throwable) {
            // Starting a thread failed: the ranges already started stop at their next checkpoint.
            if (!failure.compareAndSet(null, t)) failure.get().addSuppressed(t)
        } finally {
            repeat(ranges - 1 - started) { done.countDown() }
            uninterruptibly { done.await() }
        }
        failure.get()?.let { throw it }
        val top = TopK(k)
        for (t in tops) top.addAll(t!!)
        top.sort()
        for (i in 0 until ranges) {
            compared += counts[2 * i]
            filterTests += counts[2 * i + 1]
        }
        return top
    }

    /** What a range throws when another failed; never thrown out of [run]. */
    private class Stopped : RuntimeException(null, null, false, false)
}
