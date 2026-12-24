# Guide

How to use the Delva library, one task at a time. The [README](../README.md#quick-start) has the quick start,
[SPEC.md](SPEC.md) defines the exact semantics, and the KDoc documents every class and option.

The snippets build on each other: `store` is an open `JsonStore`, `blocking` is `store.blocking()`, and `order` is the
document inserted under [JSONPath](#jsonpath).

## Opening a store

`JsonStore` offers every operation as a suspending function; `blocking()` is a view of the same store without
coroutines. The view has no `close` of its own: closing the `JsonStore` releases both. Both are thread-safe, and one
process at a time opens a store as its `JsonStore`, its writer.

`openOrCreate` suits a program that owns its store. The other two say which one is meant: `JsonStore.create` makes a
new store and fails if the directory already has one, and `JsonStore.open` opens a store that exists, with whatever
`CreationOptions` it was created with, and fails with `StoreNotFoundException` — changing nothing — where there is
none, so a mistyped path is an error rather than a new, empty store. `JsonStore.reset` empties a store that isn't
open, leaving it as `create` left it, with the same `CreationOptions`.

## Reading beside the writer

Other processes can read the store meanwhile with `JsonStore.openSecondary`: a `SecondaryJsonStore` offers every read,
takes no lock and never writes. It reads what the writer had written when it opened, and `refresh()` catches up with
what it wrote since; results already open keep the state they started on. Code that only reads can take a
`ReadableJsonStore`, which both kinds of store are:

```kotlin
JsonStore.openSecondary(Path.of("data/store")).use { reader ->
    val db = reader.blocking()
    println(db.count(KeyValueQuery("name", JsonQueryValue.Str("ada"))))
    db.refresh() // true when the writer wrote something since
}
```

## Large documents

Large documents take the same calls — pass an `InputStream` or a `Path` instead of a string, and the document is
split and indexed as it is read:

```kotlin
val id = store.blocking().insert(Path.of("catalog-2GB.json"))
```

## Versions

Documents are immutable, so a new version of one is a new insert, and docIds grow with each insert. `replace`
inserts the new version and deletes the old one in one atomic change, and throws `WriteConflictException` without
changing anything when the old one is gone, as when another writer replaced it first:

```kotlin
val next = store.blocking().replace(listOf(id), """{"session":"s-42","state":"closed"}""")
```

In `insertAll`, `InsertSource.replaces` names the documents a source replaces, and a conflict is that source's outcome,
`InsertOutcome.Conflicted`, rather than an exception.

A search in `SearchOrder.DESCENDING` returns the newest document first, so the current version of a key is a single
hit:

```kotlin
val current = store.blocking().search(KeyValueQuery("session", JsonQueryValue.Str("s-42"), limit = 1, order = SearchOrder.DESCENDING)).use { result ->
    result.nextPage()?.hits?.single()?.readJsonAsString()
}
```

When the answer is every hit inside the current version — each item of the newest order for a session, say —
`maxDocuments` (experimental) ends the result after the hits of that many documents, and the search reads no document
past them. Here a [document filter](#document-filters) picks the session's versions:

```kotlin
@OptIn(ExperimentalDelvaApi::class)
val newestItems = JsonPathQuery(
    JsonPath.compile("$.items[*].sku"),
    order = SearchOrder.DESCENDING,
    documentFilter = DocumentFilter.compile("@.session == 's-42'"),
).withMaxDocuments(1)
val skus = store.blocking().search(newestItems).use { result -> result.iterator().asSequence().map { it.readJsonAsString() }.toList() }
```

Without it, read the descending result's hits until `docId` changes: a result reads one snapshot, so no write in between
can change which document is the newest.

## Document keys

When every document has a name of its own, create the store with a **document key**: the path of a
string member that no two visible documents share. An insert of a key that is taken throws `WriteConflictException`;
`upsert` replaces the document that has it in one atomic change; `get` finds a document by its key, and a
`DocumentKeyQuery` lists documents in key order:

```kotlin
JsonStore.create(dir, CreationOptions(documentKey = "$.session")).use { sessions ->
    val db = sessions.blocking()
    db.upsert("""{"session":"s-42","state":"open"}""")
    db.upsert("""{"session":"s-42","state":"closed"}""") // replaces the first
    val id: DocId? = db.get("s-42")
    val keys = db.search(DocumentKeyQuery(prefix = "s-")).use { result -> result.iterator().asSequence().map { it.documentKey }.toList() }
}
```

In `insertAll`, `InsertSource.onExistingKey = KeyConflict.REPLACE` upserts. A document without a string at the key's
path is rejected with `RejectReason.KEY_MISSING`.

## Types

Objects can be given a type as they are inserted, by JSON path: an RFC 9535 singular query such as `$.customer`,
or `$['@type']` for a key that needs quotes. Each document of an `insertAll` carries its own paths. The objects of a
type can then be listed, in pages or as a `Flow` that reads one snapshot:

```kotlin
store.blocking().insertAll(
    listOf(
        InsertSource("""{"order":1,"customer":{"name":"ada"}}""".byteInputStream(), mapOf("$" to "Order", "$.customer" to "Customer")),
        InsertSource("""{"invoice":7}""".byteInputStream(), mapOf("$" to "Invoice")),
    ),
)

// In a coroutine:
store.objectsOfTypeFlow("Customer").collect { node -> println(node) }
```

`objectsOfTypePage` pages them with a cursor that says when the last page was reached, `countOfType` counts them, and
`clearType` removes a type from every object in one atomic change. Types are metadata and never change the stored
JSON.

## JSONPath

JSONPath queries (RFC 9535, filters and functions included) are compiled once. `select` returns the nodelist of one
stored value, exactly as the RFC defines it; a JSONPath search returns the distinct selected nodes of every document,
and the index finds the documents from the query's filters:

```kotlin
val order = blocking.insert("""{"items":[{"sku":"A1","qty":2},{"sku":"B2","qty":0}]}""")

blocking.select(NodeRef(order, 0), JsonPath.compile("$.items[*].sku")).use { result ->
    for (node in result) println("${node.path} = ${node.readJsonAsString()}")   // $['items'][0]['sku'] = "A1" …
}

val lowStock = JsonPathQuery(JsonPath.compile("$..[?@.qty < 1].sku"))
println(blocking.explain(lowStock))                                           // QueryPlan('qty' < 1)
blocking.search(lowStock).use { result ->
    for (hit in result) println("${hit.path} = ${hit.readJsonAsString()}")    // $['items'][1]['sku'] = "B2"
}
```

A query whose filters don't narrow the documents down — `$..sku`, say — is rejected with `QueryRejectedException`
unless the query allows a full scan with `ScanPolicy.ALLOW_SCAN`. `count(query, atMost)` tells how many hits a
search has without reading them, and stops at `atMost`. To find where a value lives in a large document, read one
document as an outline with `JsonFormat(maxLevels = …)` ([below](#formatting-output)) rather than scanning every
document with `$..`.

The patterns of `match` and `search` are I-Regexp (RFC 9485), which has no inline flags, no `\d` and no lookaround.
A pattern written into the query that can never match is still valid RFC 9535, so the query compiles and finds
nothing, but its `warnings` (experimental) say why; show them to whoever wrote the query. To match either case, list
both in a class: `'[Aa]1'`.

```kotlin
@OptIn(ExperimentalDelvaApi::class)
val warnings = JsonPath.compile("$..[?match(@.sku, '(?i)a1')]").warnings.map { "offset ${it.offset}: ${it.reason}" }
println(warnings.single())   // offset 18: '(?i)a1' isn't I-Regexp (RFC 9485), so match() is false for every value: …
```

## Document filters

A **document filter** limits a search to the documents whose root meets a condition: an RFC 9535 filter
expression in which `@` is the document itself, which a path alone can't test. Its comparisons of root members with
values are index terms like the query's own, so `$..sku` needs no scan once the filter names one:

```kotlin
blocking.insert("""{"kind":"order","items":[{"sku":"C3","qty":5}]}""")
val orderSkus = JsonPathQuery(JsonPath.compile("$..sku"), documentFilter = DocumentFilter.compile("@.kind == 'order'"))
println(blocking.explain(orderSkus))                                          // QueryPlan('kind' == 'order')
blocking.search(orderSkus).use { result ->
    for (hit in result) println("${hit.path} = ${hit.readJsonAsString()}")    // $['items'][0]['sku'] = "C3"
}
```

## Vector search

An embedding is the vector of numbers a model computes from a text, so that similar texts get nearby vectors. A store
created with a **vector field** (experimental) keeps one vector per document, and a `VectorQuery` finds the documents
whose vectors are nearest to a query vector:

```kotlin
@OptIn(ExperimentalDelvaApi::class)
val chunkOptions = CreationOptions(excludedKeys = setOf("embedding"))
    .withVectorField(VectorField("$.embedding", dimensions = 3, metric = VectorMetric.COSINE))
JsonStore.create(dir, chunkOptions).use { chunks ->
    val db = chunks.blocking()
    db.insert("""{"source":"doc-17","chunk":3,"text":"…","embedding":[0.0123,-0.441,0.2087]}""")
    db.insert("""{"source":"doc-18","chunk":0,"text":"…","embedding":[-0.0123,0.441,-0.2087]}""")

    @OptIn(ExperimentalDelvaApi::class)
    val nearest = VectorQuery(floatArrayOf(0.01f, -0.4f, 0.2f), k = 10)
    db.search(nearest).use { result ->
        for (hit in result) println("%.4f %s".format(hit.distance, hit.readJsonAsString()))   // 0.0002 {"source":"doc-17",…
    }
    @OptIn(ExperimentalDelvaApi::class)
    val ofSource = nearest.withDocumentFilter(DocumentFilter.compile("@.source == 'doc-18'"))
    println(db.explain(ofSource))                                             // VectorQueryPlan(2 vectors, 'source' == 'doc-18', reads documents)
}
```

**The field.** `VectorField` names the path of the array, how many numbers it has, up to 4,096, and the metric. Like the
document key, it is fixed when the store is created. A document with nothing at the path, or `null`, has no vector and
is never a hit; a value that isn't an array of exactly that many numbers is rejected with `RejectReason.INVALID_VECTOR`,
and so is a missing one under `required = true`. Each number is read as the nearest 32-bit float, and the document
reads back as it was inserted. A store with a vector field is in a format version that earlier versions of Delva
refuse ([SPEC §11](SPEC.md#11-vector-search)).

**Distances.** A hit's `distance` is smaller the nearer it is: `1 − cos θ` under `COSINE`, the dot product negated
under `DOT_PRODUCT`, and the straight-line distance under `EUCLIDEAN`. Use the metric the model was made for; vectors
of length 1, which many models produce, rank alike under all three. Hits come nearest first, and equally near ones in
docId order, so a store and a query always give the same answer. A search returns at most `k` hits, up to 10,000, in
one result without a cursor, and reads a hit's document only when the hit is read. `maxDistance` leaves out documents
farther than it.

**Filters.** `withDocumentFilter` makes only the documents a [document filter](#document-filters) accepts candidates,
before the nearest are chosen, so the hits are the true `k` nearest of those documents, never fewer when there are that
many. The filter's comparisons of root members with literals are index terms that pick the candidates, so the more
selective the filter, the faster the search. A filter without one needs `ScanPolicy.ALLOW_SCAN`, as in a JSONPath
search, and without a filter every vector is compared. `explain` tells which: above, the index holds two vectors and
only doc-18's chunk is a candidate.

Four habits keep a store of embeddings small:

**Leave the vector's key out of the index.** The vector field doesn't change what is indexed, and each number of an
indexed array is a posting that nobody searches for, so name the key in `excludedKeys`, as above. Like the vector
field, the option is fixed when the store is created. It applies to the key at any depth, and a key–value search on
that key fails with `NOT_INDEXED` ([SPEC.md](SPEC.md#41-query)).

**Write the numbers short.** The document keeps each number as it is spelled. Nine significant digits keep any float32
exactly, and Java's `Float.toString` writes the shortest text that reads back as the same float32, which is all the
vectors of a float32 model need. A serializer that widens float32 to float64 first writes up to 17 digits. Per
document, measured on one Windows machine with 10,000 chunks of 768 dimensions, without a vector field:

| Numbers | Vector key | JSON | Stored | Index | Inserts/s |
|---|---|---|---|---|---|
| float32, shortest | excluded | 9.5 KB | 4.0 KB | 58 B | 1,370 |
| float64, 17 digits | excluded | 16.2 KB | 8.0 KB | 59 B | 1,520 |
| float32, shortest | indexed | 9.5 KB | 4.0 KB | 22.8 KB | 750 |

The vector field adds about 4 bytes per number to that, since the store keeps each vector as 32-bit floats too, and
inserts run as fast with it as without, within the noise of the measurement.

**One document per chunk.** A document has at most one vector, so store each chunk of a text as a document of its own,
with a reference to its source such as `"source": "doc-17"`. A document filter then finds a source's chunks, and
`replace` swaps one chunk without rewriting the others.

**One model per store.** Vectors from two models, or from two versions of one, can't be compared, and when their sizes
match nothing stops a search from comparing them. A new model means a new store, since the vector field is fixed.

Exact search compares every candidate's vector, so its time grows with the number of vectors and their dimensions. A
top 10, measured on the same machine, with each vector index read from the operating system's page cache rather than
the store's own:

| Vectors | Dimensions | Vector index | All | 1% filter | 10% filter | All, `mmapReads` | All, 8 threads |
|---|---|---|---|---|---|---|---|
| 10,000 | 384 | 15 MiB | 5.9 ms | 1.8 ms | 7.4 ms | 3.8 ms | 2.8 ms |
| 100,000 | 384 | 148 MiB | 51 ms | 5.4 ms | 49 ms | 39 ms | 39 ms |
| 10,000 | 768 | 30 MiB | 8.9 ms | 0.6 ms | 3.9 ms | 6.9 ms | 5.9 ms |
| 100,000 | 768 | 296 MiB | 97 ms | 5.7 ms | 46 ms | 72 ms | 44 ms |
| 10,000 | 1,536 | 59 MiB | 18 ms | 0.7 ms | 4.5 ms | 14 ms | 5.6 ms |
| 100,000 | 1,536 | 590 MiB | 195 ms | 6.3 ms | 50 ms | 160 ms | 126 ms |

A store keeps an index of up to 1/64 of the heap, and 32 MiB at most, in its own cache, and searches it faster still.
[`mmapReads`](#limits-and-sizing) cuts the time of a larger one by a quarter or more.

**Threads.** A search compares vectors on the calling thread alone unless the store is opened with
`StoreOptions().withVectorSearchThreads(n)` (experimental): then a search without a document filter splits the vector
index into up to `n` ranges of documents and compares them at once, the calling thread taking one and virtual threads
the others. The hits are the same for every `n`. The last column is the plain-read search on 8 threads; how far more
threads go depends on the cores and on the memory bandwidth, which the largest index above runs short of. An index
smaller than about 2 MiB isn't split, and a filtered search, which reads few vectors, runs on one thread.

So exact search suits stores of up to about 100,000 vectors where 0.05 to 0.2 seconds per search is fine, and larger
ones whose searches are filtered. Past that, it is too slow: quantized scans and an approximate index are on the
[roadmap](ROADMAP.md#engine).
[`EmbeddingSearch`](../delva-examples/README.md) in delva-examples is a whole program.

## Templates

A **template** is a query or a document filter with `${name}` placeholders where literals go. It is
compiled once, and each `bind` puts values in as literals, never as text, so no value can change what the query asks:

```kotlin
val qtyOf = JsonPathTemplate.compile("$..[?@.sku == \${sku}].qty")
val a1 = JsonPathQuery(qtyOf.bind("sku" to JsonQueryValue.Str("A1")))
println(a1.path)                                                              // $..[?@.sku == 'A1'].qty
blocking.search(a1).use { result -> for (hit in result) println(hit.readJsonAsString()) }   // 2
```

## Node paths

Every search hit knows where it is: `path` is its Normalized Path from the document root, for key–value hits too,
and `pathOf` names any node:

```kotlin
blocking.search(KeyValueQuery("sku", JsonQueryValue.Str("B2"), ResultMode.CONTAINING_ELEMENT)).use { result ->
    for (hit in result) println(hit.path)                                     // $['items'][1]
}
println(blocking.pathOf(NodeRef(order, 6)))                                   // $['items'][1]['sku']
```

## Formatting output

Hits and selected nodes are read as compact JSON by default. A `JsonFormat` pretty-prints them instead, putting a
container on one line when it fits the line width and within the element and depth limits you set, and breaking it
one element per line otherwise — still streamed, with memory independent of the node's size:

```kotlin
blocking.select(NodeRef(order, 0), JsonPath.compile("$")).use { result ->
    println(result.iterator().next().readJsonAsString(JsonFormat(lineWidth = 32)))
}
// {
//   "items": [
//     {"sku": "A1", "qty": 2},
//     {"sku": "B2", "qty": 0}
//   ]
// }
```

`JsonFormat(lineWidth = 0)` breaks every container, the layout of kotlinx.serialization's `prettyPrint`;
`maxInlineElements` and `maxInlineDepth` keep long or deeply nested containers off one line whatever the width.
`maxLevels` gives an outline instead: containers nested deeper are written as `{...}` and `[...]`, so
`JsonFormat(maxLevels = 0)` shows just the node's own elements — `{"items": [...]}` for the order above.

## Limits and sizing

Defaults are set so a store works on any heap. The limits a document must meet, and their defaults, are in
[SPEC.md](SPEC.md#13-limits), and those of a JSONPath query in its [section 10.1](SPEC.md#101-queries). Every option is
documented, with its range, in `CreationOptions`, for what is fixed when a store is created, or in `StoreOptions`, for
what may change at every open.

**Index size depends on your data, and can exceed the size of the documents.** The index holds a posting per indexed
key–value pair, so data made of many small records with mostly distinct values indexes far more heavily than data
with repetition: measured on one 46 MB document the index is about 37 % of the raw JSON, while on generated catalogs
of ~2 KiB records it is 120–155 %. If that matters for your data, the index controls — `indexedKeys`, `excludedKeys`,
`minIndexedStringBytes`, `maxIndexedStringBytes` and `hashTerms` — restrict what is indexed, and are fixed when the
store is created; [SPEC.md](SPEC.md#41-query) says what each one leaves searchable.

Fragment payloads are compressed by default (deflate, with dictionaries trained on what is inserted), which is what
keeps stored bytes well below the raw JSON. Compression costs between nothing and 40 % of ingest throughput,
depending on the data and the heap, and is close to free on reads; `StoreOptions.compression` turns it off. Each
payload records how it was stored, so a store written with compression reads back either way and the option only
chooses what new writes do.

Strings compare by exact code points, so the two spellings of `"é"` are two strings. Where your data or your users
mix spellings, create the store with `CreationOptions(normalization = Normalization.NFC)` to make them one; documents
then read back normalized rather than as inserted, and [SPEC.md](SPEC.md#21-strings) has the rest of the rules. ASCII
and text that is already normalized cost only a scan.

**A vector index costs heap per block.** An open store keeps about 40 bytes of heap for each block of its vector
index, beside the budgets the options set. A block is 8 KiB, so from 1,024 dimensions up each vector has a block of its
own: a million vectors of 1,536 dimensions hold about 40 MB of heap, which no option bounds. Smaller vectors share
blocks, about seven to a block at 256 dimensions, and cost a fraction of that.

`StoreOptions.mmapReads` reads sealed segment files through memory mappings instead of positional reads, which saves
a copy per block and leaves the pages to the OS. It is off by default: on Windows a mapped file cannot be deleted, so
a compaction that retires a mapped segment waits for its readers to let go. It is worth trying on read-heavy stores
whose segments fit in memory.

## Using it from Java

Delva is a Kotlin API. `DocId` is a value class, so a function with one directly in its signature, such as `insert`,
`upsert`, `replace`, `delete` or `get`, has a JVM name Java cannot spell, and Java cannot create a `DocId` either. The
blocking functions without one keep their names, so Java can search, count, select, compare and verify, and call
`insertAll` and `deleteAll`, whose `DocId`s are inside collections and opaque there. `Durability` has a static
`periodic(java.time.Duration)` factory, which stands in for a constructor Java cannot call. A Java facade is on the
[roadmap](ROADMAP.md).

## Compatibility

This covers Delva's modules: delva, delva-kotlinx-serialization and delva-cli, which share one version. cli-kit has
versions of its own, under the [policy in its README](../cli-kit/README.md#versioning).

Until 1.0, the public API and the on-disk format can change in incompatible ways between minor versions. A store
written by one version is not guaranteed to be readable by another; the format version in the store's metadata makes
such a mismatch an `UnsupportedFormatException` rather than a misread, and `JsonStore.probe` tells
whether a store opens without opening it ([SPEC §8](SPEC.md#8-consistency)).

Delva is compiled with Kotlin language and API version 2.4, so it needs the Kotlin 2.4 standard library or newer,
whichever compiler a release was built with. Raising that floor is an incompatible change, made only in a minor
version and named in the changelog.

Delva can be embedded in an IntelliJ Platform plugin for IDEs from 2026.2, the first that run on a JDK Delva needs.
The plugin must use the IDE's Kotlin standard library and kotlinx-coroutines rather than bundle its own, since a
second kotlinx-coroutines breaks the platform's: set `kotlin.stdlib.default.dependency=false` and exclude both from
the Delva dependency, as [Delva Tools](../delva-intellij-plugin/README.md) does. The IDE's kotlinx-coroutines can be
older than the one Delva is built with, so the IntelliJ Plugin Verifier, which checks the bundled Delva jar against
each IDE, is what says whether a Delva release runs in it.

Two opt-in markers qualify the API within a release:

- `@ExperimentalDelvaApi` marks what is new and may still change, in signature or behaviour, in a minor release. Using
  it needs `@OptIn(ExperimentalDelvaApi::class)`. The mark is lifted once a release has shipped a declaration
  unchanged, and the [changelog](../CHANGELOG.md) says when.
- `@DelvaImplementationApi` marks the interfaces that are Delva's to implement: `ReadableJsonStore`, `JsonStore`,
  `SecondaryJsonStore`, their blocking faces, `SearchResult`, `SearchHit`, `VectorSearchResult`, `VectorHit`,
  `SelectResult` and `SelectedNode`; and the constructors of what they return, such as `SearchPage` and `QueryPlan`.
  Calling the interfaces needs no opt-in. Implementing one, or constructing a result for it to return, as a test fake
  does, needs `@OptIn(DelvaImplementationApi::class)`, because minor releases add members and parameters to them.
