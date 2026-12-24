package app.oreshkov.delva

/**
 * The options of one open store, which may differ at every open. Every option has a safe default, so `StoreOptions()`
 * opens a store that works on any heap; the values below bound what a store does, never how much of the JVM's heap
 * it needs, which the engine derives from the heap it runs on. The options fixed when a store is created are
 * [CreationOptions].
 *
 * | Option | Default | Range |
 * |---|---|---|
 * | [encoderBudgetBytes] | 8 MiB, or `2 × fragmentBytes` if that is more | ≥ `2 × fragmentBytes`, ≤ 1 GiB |
 * | [maxDepth] | 1024 | 1 … 1 000 000 |
 * | [maxDocumentBytes] | unlimited | ≥ 1 |
 * | [maxStringBytes] | unlimited | ≥ 0 |
 * | [ioParallelism] | 16 | 1 … 1024 |
 * | [durability] | [Durability.SyncEachBatch] | |
 * | [compression] | true | |
 * | [mmapReads] | false | |
 * | [vectorSearchThreads] | 1 | 1 … 256 |
 *
 * Options are values: two instances with the same settings are equal, and [copy] derives a variant, such as
 * `StoreOptions().copy(compression = false)`. [vectorSearchThreads] is still experimental, so it is set with
 * [withVectorSearchThreads] instead.
 *
 * - [encoderBudgetBytes]: pending bytes an insert keeps before it writes fragments early; `null` for the default. It
 *   only steers how new inserts are split. Opening a store fails with [IllegalArgumentException] when it is below
 *   twice the store's [CreationOptions.fragmentBytes].
 * - [maxDepth], [maxDocumentBytes], [maxStringBytes]: limits of SPEC.md §1.3; a document over one of them is rejected
 *   with [RejectReason.LIMIT_EXCEEDED].
 * - [ioParallelism]: threads for the suspending operations of [JsonStore]. Inserts that read a stream run on as many
 *   again, so that slow streams hold up nothing else.
 * - [durability]: when acknowledged writes are synced to disk.
 * - [compression]: compress fragment payloads. Each payload records how it was stored, so a store written with
 *   compression reads back with it off and the other way round; the option only chooses what new writes do.
 * - [mmapReads]: read sealed segment files through memory mappings instead of positional reads. Saves a copy per block
 *   read and leaves the pages to the OS. Off by default: on Windows a mapped file can't be deleted, so a compaction
 *   that retires a mapped segment waits for its readers, and a store that maps far more than the machine's memory
 *   pages harder than it reads. Try it on read-heavy stores whose segments fit in memory.
 * - [vectorSearchThreads]: threads one vector search compares vectors on (SPEC.md §11.3), set with
 *   [withVectorSearchThreads].
 */
public class StoreOptions private constructor(
    // First, so that this constructor's JVM signature differs from the public one.
    private val vectorThreads: Int,
    public val encoderBudgetBytes: Int?,
    public val maxDepth: Int,
    public val maxDocumentBytes: Long,
    public val maxStringBytes: Long,
    public val ioParallelism: Int,
    public val durability: Durability,
    public val compression: Boolean,
    public val mmapReads: Boolean,
) {
    /** Options with these settings, each in the range the class's table gives; [withVectorSearchThreads] sets [vectorSearchThreads]. */
    public constructor(
        encoderBudgetBytes: Int? = null,
        maxDepth: Int = 1024,
        maxDocumentBytes: Long = Long.MAX_VALUE,
        maxStringBytes: Long = Long.MAX_VALUE,
        ioParallelism: Int = 16,
        durability: Durability = Durability.SyncEachBatch,
        compression: Boolean = true,
        mmapReads: Boolean = false,
    ) : this(1, encoderBudgetBytes, maxDepth, maxDocumentBytes, maxStringBytes, ioParallelism, durability, compression, mmapReads)

    /** Options with every default; the JVM constructor without arguments, which the one above no longer makes. */
    public constructor() : this(encoderBudgetBytes = null)

    /**
     * How many threads a vector search without a document filter compares vectors on: the calling thread, and virtual
     * threads the search starts for the rest, each comparing the vectors of a range of documents. The hits are the same
     * for every number; 1, the default, starts no thread. More threads shorten a search of a large vector index, as
     * far as the cores and the memory bandwidth go, and the store splits a search only where each range holds at least
     * 1 MiB of vectors. A search with a document filter runs on the calling thread alone. Set with
     * [withVectorSearchThreads].
     */
    @ExperimentalDelvaApi
    public val vectorSearchThreads: Int get() = vectorThreads

    init {
        require(vectorThreads in 1..MAX_VECTOR_SEARCH_THREADS) { "vectorSearchThreads $vectorThreads outside 1..$MAX_VECTOR_SEARCH_THREADS" }
        require(encoderBudgetBytes == null || encoderBudgetBytes in 2 * CreationOptions.MIN_FRAGMENT_BYTES..MAX_ENCODER_BUDGET_BYTES) {
            "encoderBudgetBytes $encoderBudgetBytes outside ${2 * CreationOptions.MIN_FRAGMENT_BYTES}..$MAX_ENCODER_BUDGET_BYTES"
        }
        require(maxDepth in 1..MAX_DEPTH_LIMIT) { "maxDepth $maxDepth outside 1..$MAX_DEPTH_LIMIT" }
        require(maxDocumentBytes > 0) { "maxDocumentBytes must be positive, was $maxDocumentBytes" }
        require(maxStringBytes >= 0) { "maxStringBytes must not be negative, was $maxStringBytes" }
        require(ioParallelism in 1..MAX_IO_PARALLELISM) { "ioParallelism $ioParallelism outside 1..$MAX_IO_PARALLELISM" }
    }

    /** The encoder budget a store with fragments of [fragmentBytes] uses: [encoderBudgetBytes], or the default. */
    internal fun encoderBudgetBytesFor(fragmentBytes: Int): Int =
        encoderBudgetBytes ?: maxOf(DEFAULT_ENCODER_BUDGET_BYTES, 2 * fragmentBytes)

    /** These options with the given ones changed, [vectorSearchThreads] kept; the result is validated like a new instance. */
    public fun copy(
        encoderBudgetBytes: Int? = this.encoderBudgetBytes,
        maxDepth: Int = this.maxDepth,
        maxDocumentBytes: Long = this.maxDocumentBytes,
        maxStringBytes: Long = this.maxStringBytes,
        ioParallelism: Int = this.ioParallelism,
        durability: Durability = this.durability,
        compression: Boolean = this.compression,
        mmapReads: Boolean = this.mmapReads,
    ): StoreOptions = StoreOptions(
        vectorThreads, encoderBudgetBytes, maxDepth, maxDocumentBytes, maxStringBytes, ioParallelism, durability, compression, mmapReads,
    )

    /** These options with [vectorSearchThreads] set to [threads], from 1 to [MAX_VECTOR_SEARCH_THREADS]. */
    @ExperimentalDelvaApi
    public fun withVectorSearchThreads(threads: Int): StoreOptions = StoreOptions(
        threads, encoderBudgetBytes, maxDepth, maxDocumentBytes, maxStringBytes, ioParallelism, durability, compression, mmapReads,
    )

    override fun equals(other: Any?): Boolean =
        other is StoreOptions && other.encoderBudgetBytes == encoderBudgetBytes && other.maxDepth == maxDepth &&
            other.maxDocumentBytes == maxDocumentBytes && other.maxStringBytes == maxStringBytes &&
            other.ioParallelism == ioParallelism && other.durability == durability && other.compression == compression &&
            other.mmapReads == mmapReads && other.vectorThreads == vectorThreads

    override fun hashCode(): Int = listOf(
        encoderBudgetBytes, maxDepth, maxDocumentBytes, maxStringBytes, ioParallelism, durability, compression, mmapReads, vectorThreads,
    ).hashCode()

    override fun toString(): String = buildString {
        append("StoreOptions(")
        if (encoderBudgetBytes != null) append("encoderBudgetBytes=").append(encoderBudgetBytes).append(", ")
        append("maxDepth=").append(maxDepth)
        if (maxDocumentBytes != Long.MAX_VALUE) append(", maxDocumentBytes=").append(maxDocumentBytes)
        if (maxStringBytes != Long.MAX_VALUE) append(", maxStringBytes=").append(maxStringBytes)
        append(", ioParallelism=").append(ioParallelism)
        append(", durability=").append(durability)
        if (!compression) append(", compression=false")
        if (mmapReads) append(", mmapReads=true")
        if (vectorThreads != 1) append(", vectorSearchThreads=").append(vectorThreads)
        append(')')
    }

    public companion object {
        /** The encoder budget when none is given, unless twice the fragment size is more. */
        public const val DEFAULT_ENCODER_BUDGET_BYTES: Int = 8 * 1024 * 1024

        /** Largest [encoderBudgetBytes]: an insert's pending bytes are held on the heap. */
        public const val MAX_ENCODER_BUDGET_BYTES: Int = 1024 * 1024 * 1024

        /** Largest [maxDepth]; the splitter keeps per-level state, so depth costs memory. */
        public const val MAX_DEPTH_LIMIT: Int = 1_000_000

        /** Largest [ioParallelism]. */
        public const val MAX_IO_PARALLELISM: Int = 1024

        /** Largest [vectorSearchThreads]. */
        public const val MAX_VECTOR_SEARCH_THREADS: Int = 256
    }
}
