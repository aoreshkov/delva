package app.oreshkov.delva.internal.query

import app.oreshkov.delva.CorruptionException
import app.oreshkov.delva.VectorMetric
import app.oreshkov.delva.internal.bytes.BigEndian
import app.oreshkov.delva.internal.lsm.SegmentCursor
import app.oreshkov.delva.internal.lsm.SegmentHandle
import app.oreshkov.delva.internal.lsm.VectorEntry
import app.oreshkov.delva.internal.lsm.VectorMemtable
import app.oreshkov.delva.internal.lsm.VectorSegments
import app.oreshkov.delva.internal.lsm.Version
import app.oreshkov.delva.internal.vector.VectorDistance
import app.oreshkov.delva.internal.visibility.Visibility

/**
 * The vector index of one [Version] in ascending docId order from [start] on: its memtables and vector segments merged,
 * each docId once, read from the newest source that has it. [docId] is [Long.MAX_VALUE] after the last. Segment blocks
 * that aren't cached are added to the cache only with [admit]. Not thread-safe.
 */
internal class VectorScan(version: Version, dimensions: Int, admit: Boolean = true, start: Long = 0) {
    private abstract class Source {
        /** The current entry's docId, [Long.MAX_VALUE] after the last. */
        abstract val docId: Long

        /** Moves to the first entry at or past [target]; never moves back. */
        abstract fun seek(target: Long)

        /** The distance from [distance]'s query to the current entry's vector. */
        abstract fun distance(distance: VectorDistance): Float
    }

    private class MemtableSource(private val memtable: VectorMemtable, start: Long) : Source() {
        private var entries: Iterator<VectorEntry> = memtable.entries(start)
        private var entry: VectorEntry? = null
        override var docId: Long = Long.MAX_VALUE
            private set

        init {
            step()
        }

        private fun step() {
            entry = if (entries.hasNext()) entries.next() else null
            docId = entry?.docId ?: Long.MAX_VALUE
        }

        override fun seek(target: Long) {
            if (target <= docId) return
            // The next entry is usually the one: a scan seeks one past the current docId.
            step()
            if (docId < target) {
                entries = memtable.entries(target)
                step()
            }
        }

        override fun distance(distance: VectorDistance): Float = entry!!.let { distance.to(it.values, it.squares) }
    }

    private class SegmentSource(private val segment: SegmentHandle, private val dimensions: Int, admit: Boolean, start: Long) : Source() {
        private val reader = segment.reader
        // Each vector is scored before the cursor moves on, so its runs can share one buffer.
        private val cursor: SegmentCursor = reader.cursor(admit, READ_AHEAD_BYTES, reuseRun = true)
        private val key = ByteArray(VectorSegments.KEY_BYTES)
        override var docId: Long = Long.MAX_VALUE
            private set

        init {
            // A scan of a later range seeks its start rather than read the first block for nothing.
            val found = when {
                start == 0L -> cursor.first()
                start > reader.stats.maxDocId -> false
                else -> cursor.seekCeiling(VectorSegments.key(start))
            }
            if (found) docId = VectorSegments.docIdOf(cursor, reader.source)
        }

        override fun seek(target: Long) {
            if (target <= docId) return
            if (target > reader.stats.maxDocId) {
                docId = Long.MAX_VALUE
                return
            }
            BigEndian.putLong(key, 0, target)
            // A target in a later block is sought there directly: stepping first would read the next block for nothing.
            if (!reader.blockEndsBefore(cursor.block, key, 0, key.size)) {
                val previous = docId
                // Step once, which a scan nearly always needs; seek within the block only to skip further.
                docId = if (cursor.next()) VectorSegments.docIdOf(cursor, reader.source) else Long.MAX_VALUE
                if (docId <= previous) throw CorruptionException(reader.source, "vector of document $docId after document $previous")
                if (docId >= target) return
            }
            docId = if (cursor.seekCeiling(key)) VectorSegments.docIdOf(cursor, reader.source) else Long.MAX_VALUE
        }

        override fun distance(distance: VectorDistance): Float = VectorSegments.distance(cursor, dimensions, distance, reader.source)

        override fun toString(): String = segment.reader.source
    }

    // Newest first, so that a docId in two sources is read from the newer, as lookups do.
    private val sources: Array<Source> = buildList<Source> {
        for (m in version.memtables) if (!m.vectors.isEmpty) add(MemtableSource(m.vectors, start))
        for (s in version.vectorSegments.asReversed()) add(SegmentSource(s, dimensions, admit, start))
    }.toTypedArray()

    var docId: Long = minDocId()
        private set

    private fun minDocId(): Long {
        var min = Long.MAX_VALUE
        for (s in sources) if (s.docId < min) min = s.docId
        return min
    }

    /** Moves to the first vector at or past [target]; never moves back. */
    fun seek(target: Long) {
        if (target <= docId) return
        for (s in sources) s.seek(target)
        docId = minDocId()
    }

    /** The distance from [distance]'s query to the vector at [docId]. */
    fun distance(distance: VectorDistance): Float {
        for (s in sources) if (s.docId == docId) return s.distance(distance)
        throw NoSuchElementException("no vector after the last")
    }

    /** Where the vector at [docId] is read from, for messages. */
    fun sourceName(): String = sources.firstOrNull { it.docId == docId }?.let { if (it is SegmentSource) it.toString() else "vector memtable" } ?: "vector index"

    companion object {
        /**
         * Bytes a scan reads at once when it moves on to the next block: vector blocks are small so that a selective
         * filter reads little per vector, and reading ahead keeps a full scan to as few reads as large blocks would.
         */
        const val READ_AHEAD_BYTES: Int = 64 * 1024

        /**
         * Where a scan of [version]'s vector index splits into at most [ranges] docId ranges, none of fewer than
         * [minBytes] of its largest segment, which holds nearly every vector once compaction has run: the first docId of
         * each range after the first, at block boundaries of that segment so that the ranges hold about as many blocks
         * each. Empty when the index is too small to split.
         */
        fun splitPoints(version: Version, ranges: Int, minBytes: Long): LongArray {
            val largest = version.vectorSegments.maxByOrNull { it.reader.fileBytes }?.reader ?: return LongArray(0)
            val n = minOf(ranges.toLong(), largest.fileBytes / maxOf(1, minBytes), largest.blockCount.toLong()).toInt()
            if (n <= 1) return LongArray(0)
            return LongArray(n - 1) { j ->
                val block = ((j + 1).toLong() * largest.blockCount / n).toInt()
                val lastKey = largest.lastKeyOf(block - 1)
                if (lastKey.size != VectorSegments.KEY_BYTES) throw CorruptionException(largest.source, "vector-index key of ${lastKey.size} bytes")
                BigEndian.getLong(lastKey, 0) + 1
            }
        }
    }
}

/** Every docId, for a vector search that no index term narrows: seeking to a docId always lands on it. */
internal class EveryDocument : Candidates(descending = false) {
    override var docId: Long = 0
        private set

    override fun seek(target: Long) {
        if (target > docId) docId = target
    }
}

/**
 * Runs one exact vector search over one snapshot (SPEC.md §11.3): every visible document of [candidates] that has a
 * vector in [vectors] is compared with the query; the [k] nearest within [maxDistance] are kept, ordered by distance
 * and then docId. The two streams meet by seeking each to the other's docId, so a selective filter skips most
 * vectors, and an [EveryDocument] candidate stream makes it a scan of the vector index.
 *
 * [accept], the document filter, is tested only on a candidate near enough to enter the result as it stands. The
 * filter depends on the document alone, so the result is the one testing every candidate would give, while documents
 * that can't be among the [k] nearest are never read. [checkpoint] runs every [CHECK_EVERY] steps of the merge, each
 * of which reads at most one candidate and one vector, so a long search notices a closed store or a cancelled caller
 * even when it compares nothing: when every vector it meets is deleted, or no candidate has one.
 *
 * With [start] and [end] it searches the docIds `[start, end)` alone, [vectors] having been opened at [start]: the
 * [k] nearest of a store are the [k] nearest of the hits of searches over ranges that cover it, which is how a search
 * is split across threads.
 */
internal class VectorSearch(
    private val vectors: VectorScan,
    private val candidates: Candidates,
    private val visibility: Visibility,
    private val distance: VectorDistance,
    private val k: Int,
    private val maxDistance: Float?,
    private val accept: ((Long) -> Boolean)?,
    private val start: Long = 0,
    private val end: Long = Long.MAX_VALUE,
    private val checkpoint: () -> Unit,
) {
    /** Vectors compared with the query, for tests. */
    var compared: Long = 0
        private set

    /** Documents whose filter was tested, for tests. */
    var filterTests: Long = 0
        private set

    private val top = TopK(k)

    /** Runs the search; the hits are [TopK.docIds] and [TopK.distances], nearest first unless [sorted] is false. */
    fun run(sorted: Boolean = true): TopK {
        var target = start
        var steps = 0L
        while (true) {
            if (++steps % CHECK_EVERY == 0L) checkpoint()
            candidates.seek(target)
            val c = candidates.docId
            if (c == candidates.exhausted || c >= end) break
            vectors.seek(c)
            val v = vectors.docId
            if (v >= end) break
            if (v != c) {
                target = v
                continue
            }
            target = v + 1
            if (!visibility.isVisible(v)) continue
            compared++
            val d = vectors.distance(distance)
            if (d.isNaN()) throw CorruptionException(vectors.sourceName(), nanDistance(v))
            if (maxDistance != null && d > maxDistance) continue
            if (!top.admits(d, v)) continue
            if (accept != null) {
                filterTests++
                if (!accept(v)) continue
            }
            top.add(d, v)
        }
        if (sorted) top.sort()
        return top
    }

    /**
     * Why the vector of [docId] gave a distance that isn't a number: a value that isn't finite under any metric, and
     * under COSINE also a stored sum of squares that isn't a positive number.
     */
    private fun nanDistance(docId: Long): String {
        val squares = if (distance.metric == VectorMetric.COSINE) ", or its stored sum of squares isn't a positive number" else ""
        return "the vector of document $docId gives a distance that isn't a number: a value isn't finite$squares"
    }

    companion object {
        const val CHECK_EVERY: Long = 256
    }
}

/**
 * The [k] smallest `(distance, docId)` pairs seen, as a max-heap with the farthest on top; [sort] orders them nearest
 * first. Memory is `12 × k` bytes, grown as hits come.
 */
internal class TopK(private val k: Int) {
    var distances = FloatArray(minOf(k, 64))
        private set
    var docIds = LongArray(minOf(k, 64))
        private set
    var size = 0
        private set

    /** Whether `(d, docId)` would be kept: the heap isn't full, or it is nearer than the farthest kept. */
    fun admits(d: Float, docId: Long): Boolean = size < k || less(d, docId, distances[0], docIds[0])

    /** Adds `(d, docId)`, which [admits]; drops the farthest when full. */
    fun add(d: Float, docId: Long) {
        if (size < k) {
            if (size == distances.size) {
                val grown = minOf(k, size * 2)
                distances = distances.copyOf(grown)
                docIds = docIds.copyOf(grown)
            }
            var i = size++
            while (i > 0) {
                val parent = (i - 1) / 2
                if (!less(distances[parent], docIds[parent], d, docId)) break
                distances[i] = distances[parent]
                docIds[i] = docIds[parent]
                i = parent
            }
            distances[i] = d
            docIds[i] = docId
        } else {
            siftDown(0, d, docId, size)
        }
    }

    /** Puts `(d, docId)` at [start] of the heap of the first [n] entries and moves it down to its place. */
    private fun siftDown(start: Int, d: Float, docId: Long, n: Int) {
        var i = start
        while (true) {
            var child = 2 * i + 1
            if (child >= n) break
            if (child + 1 < n && less(distances[child], docIds[child], distances[child + 1], docIds[child + 1])) child++
            if (!less(d, docId, distances[child], docIds[child])) break
            distances[i] = distances[child]
            docIds[i] = docIds[child]
            i = child
        }
        distances[i] = d
        docIds[i] = docId
    }

    /** Adds the entries of [other] that it [admits], which leaves the [k] smallest of both. */
    fun addAll(other: TopK) {
        for (i in 0 until other.size) {
            val d = other.distances[i]
            val docId = other.docIds[i]
            if (admits(d, docId)) add(d, docId)
        }
    }

    /** Orders the entries nearest first, by heap sort in place. */
    fun sort() {
        var n = size
        while (n > 1) {
            n--
            val d = distances[n]
            val docId = docIds[n]
            distances[n] = distances[0]
            docIds[n] = docIds[0]
            siftDown(0, d, docId, n)
        }
    }

    private companion object {
        /** By distance, then docId. Distances are never NaN, and zero is never negative. */
        fun less(d1: Float, id1: Long, d2: Float, id2: Long): Boolean = d1 < d2 || (d1 == d2 && id1 < id2)
    }
}
