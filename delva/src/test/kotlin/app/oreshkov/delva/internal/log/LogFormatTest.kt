package app.oreshkov.delva.internal.log

import app.oreshkov.delva.CorruptionException
import app.oreshkov.delva.UnsupportedFormatException
import app.oreshkov.delva.VectorField
import app.oreshkov.delva.VectorMetric
import app.oreshkov.delva.internal.bits.DocIdSet
import app.oreshkov.delva.internal.bytes.ByteReader
import app.oreshkov.delva.internal.bytes.Crc32c
import app.oreshkov.delva.internal.bytes.GrowableBytes
import app.oreshkov.delva.internal.bytes.LittleEndian
import app.oreshkov.delva.internal.compress.CompressionDictionary
import app.oreshkov.delva.internal.compress.CompressionOptions
import app.oreshkov.delva.internal.compress.DictionaryFiles
import app.oreshkov.delva.internal.compress.FragmentCodecs
import app.oreshkov.delva.internal.io.OpenMode
import app.oreshkov.delva.internal.io.SimulatedFileSystemIo
import app.oreshkov.delva.internal.log.FragmentView
import app.oreshkov.delva.internal.lsm.SegmentFormat
import app.oreshkov.delva.internal.payload.FragmentContext
import app.oreshkov.delva.internal.payload.FragmentKind
import app.oreshkov.delva.internal.payload.PayloadFormat
import app.oreshkov.delva.internal.types.TypeDictionary
import app.oreshkov.delva.testkit.Golden
import app.oreshkov.delva.testkit.toHex
import java.io.IOException
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val MANIFEST_PATH: Path = Path.of("db", "MANIFEST-000006")

/** A vector with negative zero, the largest float32 and the smallest subnormal. */
private val VECTOR = floatArrayOf(1f, -0f, Float.MAX_VALUE, Float.MIN_VALUE)

class LogFormatTest {
    private fun commit(): CommitInfo = CommitInfo().apply {
        docId = 42
        flags = ControlRecords.COMMIT_IMPLICIT_BEGIN
        fragmentCount = 3
        rootKind = FragmentKind.SUBTREE
        rootHashHigh = 0x0123456789ABCDEFL
        rootHashLow = -2
        encodedBytes = 1000
        extents.add(5, 64, 128)
        extents.add(5, 128, 200)
        extents.add(9, 64, 96)
    }

    private fun relocate(): RelocateInfo = RelocateInfo().apply {
        oldFileNo = 5
        fragmentCount = 3
        extents.add(12, 64, 1024)
        extents.add(13, 64, 200)
    }

    private val stored = FragmentCodecs(CompressionOptions.DISABLED)

    private fun record(write: (GrowableBytes) -> Unit): ByteArray = GrowableBytes(64).also(write).toByteArray()

    @Test
    fun `record layouts match the golden file`() {
        val lines = ArrayList<String>()
        val header = ByteArray(LogFormat.HEADER_BYTES)
        LogFormat.writeHeader(header, control = true, fileNo = 2, createdLsn = 17, laneId = 0)
        lines += "header-control ${header.toHex()}"
        LogFormat.writeHeader(header, control = false, fileNo = 3, createdLsn = 0, laneId = 1)
        lines += "header-lane-L1 ${header.toHex()}"
        LogFormat.writeHeader(header, control = false, fileNo = 12, createdLsn = 0, laneId = LogFormat.LANE_GC)
        lines += "header-lane-G ${header.toHex()}"
        lines += "begin ${record { ControlRecords.writeBegin(it, 7, 42, 1) }.toHex()}"
        lines += "commit ${record { ControlRecords.writeCommit(it, 8, commit()) }.toHex()}"
        lines += "abort ${record { ControlRecords.writeAbort(it, 9, 42, 4) }.toHex()}"
        lines += "seal ${record { ControlRecords.writeSeal(it, 3) }.toHex()}"
        lines += "typedef ${record { ControlRecords.writeTypeDef(it, 11, 2, "Orderé") }.toHex()}"
        lines += "type-at-insert ${record { ControlRecords.writeType(it, 12, 42, 7, 2, ControlRecords.TYPE_AT_INSERT) }.toHex()}"
        lines += "type-none-first ${record { ControlRecords.writeType(it, 13, 42, 7, 0, ControlRecords.TYPE_FIRST or ControlRecords.TYPE_CONTINUED) }.toHex()}"
        lines += "begin-after-sync ${record { ControlRecords.writeBegin(it, 10, 43, 1) }.also { LogFormat.addRecordFlags(it, 0, LogFormat.RECORD_FLAG_AFTER_SYNC) }.toHex()}"
        val deleted = longArrayOf(7, 42, 300)
        lines += "delete ${record { ControlRecords.writeDelete(it, 14, deleted, 0, 3, ControlRecords.DELETE_FIRST) }.toHex()}"
        lines += "delete-continued ${record { ControlRecords.writeDelete(it, 15, deleted, 1, 2, ControlRecords.DELETE_CONTINUED) }.toHex()}"
        lines += "delete-at-insert ${record { ControlRecords.writeDelete(it, 17, deleted, 0, 2, ControlRecords.DELETE_AT_INSERT or ControlRecords.DELETE_FIRST, insertDocId = 301) }.toHex()}"
        lines += "commit-replaces ${record { ControlRecords.writeCommit(it, 18, commit().also { c -> c.flags = ControlRecords.COMMIT_IMPLICIT_BEGIN or ControlRecords.COMMIT_REPLACES }) }.toHex()}"
        val key = "items".toByteArray()
        val context = FragmentContext().set(4, 0, key, 0, key.size, 1900)
        lines += "fragment ${record { FragmentRecords.write(it, 42, 5, FragmentKind.PART, 0, context, byteArrayOf(0, 0x30, 0), 0, 3, stored) }.toHex()}"
        val manifest = Manifest(
            6, 64 * 1024, 8 shl 20, true, nextFileNo = 10, nextDocId = 43, lastLsn = 9,
            files = listOf(ManifestFile(2, true, 0, true), ManifestFile(3, false, 1, false, committedEnd = 4096, discardedBytes = 1800)),
            indexedUpToLsn = 8, abortedFileNo = 7, typeDictionaryFileNo = 4, deletedFileNo = 9,
            segments = listOf(ManifestSegment(5, 1, 70_000), ManifestSegment(6, 2, 1234), ManifestSegment(8, 3, 512)),
            watermarks = listOf(ManifestWatermark(42, 3, 1024), ManifestWatermark(44, 0, 0)),
            dictionaries = listOf(1, 3),
        )
        lines += "relocate ${record { ControlRecords.writeRelocate(it, 16, relocate()) }.toHex()}"
        lines += "manifest ${manifest.encode().toHex()}"
        lines += "commit-keyed ${record { ControlRecords.writeCommit(it, 19, commit().also { c -> c.flags = ControlRecords.COMMIT_KEYED; c.key = "ké\u0000y".toByteArray() }) }.toHex()}"
        val keyed = Manifest(1, 4096, 8192, false, nextFileNo = 2, nextDocId = 1, lastLsn = 0, files = emptyList(), segments = listOf(ManifestSegment(1, 4, 99)), documentKey = "$.id")
        lines += "manifest-keyed ${keyed.encode().toHex()}"
        lines += "dictionary ${DictionaryFiles.encode(CompressionDictionary(3, "{\"id\":".toByteArray())).toHex()}"
        lines += "manifest-vector ${vectorManifest(VectorField("$.embedding", 768, VectorMetric.COSINE, required = true)).encode().toHex()}"
        lines += "commit-vector ${record { ControlRecords.writeCommit(it, 20, vectorCommit()) }.toHex()}"
        Golden.verify(
            "log-records.txt",
            "Fragment-log file headers, records and MANIFEST (LogFormat FORMAT_VERSION 2, Manifest FORMAT_VERSION 1, and 2 for manifest-vector and commit-vector): <case> <hex>",
            lines,
        )
    }

    /** A COMMIT with a key and a vector: the key comes first. */
    private fun vectorCommit(vector: FloatArray = VECTOR): CommitInfo = commit().also { c ->
        c.flags = ControlRecords.COMMIT_IMPLICIT_BEGIN or ControlRecords.COMMIT_KEYED or ControlRecords.COMMIT_VECTOR
        c.key = "k".toByteArray()
        c.vector = vector
    }

    @Test
    fun `a COMMIT keeps its vector bit for bit, and a damaged vector is damage`() {
        val body = ControlRecords.Body("test")
        val read = CommitInfo()
        fun decode(bytes: ByteArray, bodyLength: Int = lengthOf(bytes)) {
            body.open(bytes, LogFormat.RECORD_HEADER_BYTES, bodyLength, RecordType.COMMIT)
            body.readCommit(read)
        }
        val bytes = record { ControlRecords.writeCommit(it, 20, vectorCommit()) }
        decode(bytes)
        assertEquals(VECTOR.map { it.toRawBits() }, read.vector?.map { it.toRawBits() })
        assertEquals("k", read.key?.toString(Charsets.UTF_8))
        // A COMMIT read next into the same CommitInfo has no vector.
        decode(record { ControlRecords.writeCommit(it, 8, commit()) })
        assertNull(read.vector)

        val longest = FloatArray(VectorField.MAX_DIMENSIONS) { it.toFloat() }
        decode(record { ControlRecords.writeCommit(it, 20, vectorCommit(longest)) })
        assertEquals(longest.toList(), read.vector?.toList())

        // The vector ends the body: its one-byte count, then 4 bytes per value. Bodies are decoded unchecked.
        val values = LogFormat.RECORD_HEADER_BYTES + lengthOf(bytes) - 4 * VECTOR.size
        for ((name, bits) in listOf("NaN" to Float.NaN.toRawBits(), "infinity" to Float.NEGATIVE_INFINITY.toRawBits())) {
            val damaged = bytes.copyOf().also { LittleEndian.putInt(it, values + 4, bits) }
            assertFailsWith<CorruptionException>(name) { decode(damaged) }
        }
        val empty = bytes.copyOf().also { it[values - 1] = 0 }
        assertFailsWith<CorruptionException>("no values") { decode(empty, lengthOf(bytes) - 4 * VECTOR.size) }
        val tooLong = bytes.copyOf().also { it[values - 1] = (VECTOR.size + 1).toByte() }
        assertFailsWith<CorruptionException>("more values than the body holds") { decode(tooLong) }
        assertFailsWith<IllegalArgumentException> { record { ControlRecords.writeCommit(it, 20, vectorCommit(FloatArray(0))) } }
        assertFailsWith<IllegalStateException>("a vector without the flag") {
            record { ControlRecords.writeCommit(it, 20, commit().also { c -> c.vector = VECTOR }) }
        }
    }

    private fun vectorManifest(field: VectorField?): Manifest =
        Manifest(1, 4096, 8192, false, nextFileNo = 2, nextDocId = 1, lastLsn = 0, files = emptyList(), documentKey = "$.id", vectorField = field)

    @Test
    fun `a MANIFEST records the vector field, in format 2, and only a store with one is in format 2`() {
        for (metric in VectorMetric.entries) {
            for (required in listOf(false, true)) {
                val field = VectorField("$['the vector'][2]", 4096, metric, required)
                val bytes = vectorManifest(field).encode()
                assertEquals(Manifest.VECTOR_FORMAT_VERSION, LittleEndian.getShort(bytes, 4).toInt())
                val decoded = Manifest.decode(bytes, MANIFEST_PATH)
                assertEquals(field, decoded.vectorField)
                assertEquals(Manifest.VECTOR_FORMAT_VERSION, decoded.formatVersion)
                assertEquals(field, decoded.creationOptions().vectorField)
                assertEquals("$.id", decoded.creationOptions().documentKey)
            }
        }
        val plain = vectorManifest(null)
        assertEquals(Manifest.FORMAT_VERSION, plain.formatVersion)
        assertEquals(Manifest.FORMAT_VERSION, LittleEndian.getShort(plain.encode(), 4).toInt())
        assertNull(Manifest.decode(plain.encode(), MANIFEST_PATH).vectorField)
    }

    @Test
    fun `only a store with a vector field lists vector segments`() {
        fun manifest(field: VectorField?) = Manifest(
            1, 4096, 8192, false, nextFileNo = 3, nextDocId = 1, lastLsn = 0, files = emptyList(),
            segments = listOf(ManifestSegment(1, 4, 99), ManifestSegment(2, SegmentFormat.INDEX_VECTOR, 120)), vectorField = field,
        )
        val field = VectorField("$.v", 3, VectorMetric.DOT_PRODUCT)
        assertEquals(listOf(4, 5), Manifest.decode(manifest(field).encode(), MANIFEST_PATH).segments.map { it.index })
        val e = assertFailsWith<CorruptionException> { Manifest.decode(manifest(null).encode(), MANIFEST_PATH) }
        assertEquals("vector segment 2 in a store without a vector field", e.detail)
    }

    @Test
    fun `a damaged vector field, or a format version that doesn't fit the MANIFEST, is damage`() {
        val bytes = vectorManifest(VectorField("$.v", 3, VectorMetric.EUCLIDEAN)).encode()
        // The field's last bytes, before the checksum: dimensions:u32 | metric:u8 | flags:u8.
        val flags = bytes.size - 5
        val metric = flags - 1
        val dimensions = metric - 4
        fun damaged(offset: Int, value: Int, width: Int = 1): ByteArray = bytes.copyOf().also {
            if (width == 1) it[offset] = value.toByte() else LittleEndian.putInt(it, offset, value)
            LittleEndian.putInt(it, it.size - 4, Crc32c.of(it, 0, it.size - 4))
        }
        assertEquals("unknown vector metric 0", assertFailsWith<CorruptionException> { Manifest.decode(damaged(metric, 0), MANIFEST_PATH) }.detail)
        assertEquals("unknown vector metric 4", assertFailsWith<CorruptionException> { Manifest.decode(damaged(metric, 4), MANIFEST_PATH) }.detail)
        assertEquals("unknown vector flags 2", assertFailsWith<CorruptionException> { Manifest.decode(damaged(flags, 2), MANIFEST_PATH) }.detail)
        for (value in listOf(0, VectorField.MAX_DIMENSIONS + 1, -1)) {
            val e = assertFailsWith<CorruptionException> { Manifest.decode(damaged(dimensions, value, width = 4), MANIFEST_PATH) }
            assertEquals("invalid vector field: dimensions $value outside 1..${VectorField.MAX_DIMENSIONS}", e.detail)
        }
        // A vector field that overlaps the document key: options no store could have been created with.
        val overlapping = Manifest(1, 4096, 8192, false, nextFileNo = 2, nextDocId = 1, lastLsn = 0, files = emptyList(), vectorField = VectorField("$.id.v", 3, VectorMetric.COSINE))
        val withKey = Manifest(1, 4096, 8192, false, nextFileNo = 2, nextDocId = 1, lastLsn = 0, files = emptyList(), documentKey = "$.id")
        val spliced = spliceKey(overlapping.encode(), withKey.encode())
        assertTrue(assertFailsWith<CorruptionException> { Manifest.decode(spliced, MANIFEST_PATH) }.detail.startsWith("invalid creation options: "))
        // Format 1 bytes read as format 2 lack the field; format 2 bytes read as format 1 have bytes left over.
        assertFailsWith<CorruptionException> { Manifest.decode(withFormatVersion(vectorManifest(null).encode(), Manifest.VECTOR_FORMAT_VERSION), MANIFEST_PATH) }
        assertEquals("${1 + 3 + 4 + 1 + 1} trailing bytes", assertFailsWith<CorruptionException> { Manifest.decode(withFormatVersion(bytes, Manifest.FORMAT_VERSION), MANIFEST_PATH) }.detail)
    }

    /**
     * The MANIFEST [vector] encodes, with the empty document key it ends with replaced by the one [keyed] ends with,
     * and its checksum made to match: `$.id`, which a creation option would refuse beside the vector field.
     */
    private fun spliceKey(vector: ByteArray, keyed: ByteArray): ByteArray {
        val key = byteArrayOf(4) + "$.id".toByteArray()
        assertEquals(key.toList(), keyed.copyOfRange(keyed.size - 4 - key.size, keyed.size - 4).toList())
        // In vector: … | documentKeyLength 0 | vectorPath (1 + 6 bytes) | dimensions:4 | metric:1 | flags:1 | crc:4.
        val keyAt = vector.size - 4 - 6 - 7 - 1
        assertEquals(0, vector[keyAt].toInt())
        val out = vector.copyOfRange(0, keyAt) + key + vector.copyOfRange(keyAt + 1, vector.size)
        LittleEndian.putInt(out, out.size - 4, Crc32c.of(out, 0, out.size - 4))
        return out
    }

    @Test
    fun `records decode to what was written`() {
        val bytes = record { ControlRecords.writeCommit(it, 8, commit()) }
        val body = ControlRecords.Body("test")
        body.open(bytes, LogFormat.RECORD_HEADER_BYTES, lengthOf(bytes), RecordType.COMMIT)
        val read = CommitInfo()
        body.readCommit(read)
        assertEquals(8, body.lsn)
        assertEquals(42, read.docId)
        assertTrue(read.implicitBegin)
        assertEquals(listOf(Triple(5L, 64L, 200L), Triple(9L, 64L, 96L)), (0 until read.extents.count).map { Triple(read.extents.fileNo(it), read.extents.start(it), read.extents.end(it)) })
        assertEquals(0x0123456789ABCDEFL, read.rootHashHigh)
        assertEquals(null, read.key)

        val keyed = record { ControlRecords.writeCommit(it, 19, commit().also { c -> c.flags = ControlRecords.COMMIT_KEYED; c.key = "ké\u0000y".toByteArray() }) }
        body.open(keyed, LogFormat.RECORD_HEADER_BYTES, lengthOf(keyed), RecordType.COMMIT)
        body.readCommit(read)
        assertEquals("ké\u0000y", read.key?.toString(Charsets.UTF_8))
        val keyedManifest = Manifest(1, 4096, 8192, false, nextFileNo = 2, nextDocId = 1, lastLsn = 0, files = emptyList(), documentKey = "$['the id']")
        assertEquals("$['the id']", Manifest.decode(keyedManifest.encode(), MANIFEST_PATH).creationOptions().documentKey)

        val typeDef = record { ControlRecords.writeTypeDef(it, 11, 2, "Orderé") }
        body.open(typeDef, LogFormat.RECORD_HEADER_BYTES, lengthOf(typeDef), RecordType.TYPEDEF)
        assertEquals(2, body.readTypeDef())
        assertEquals("Orderé", body.typeName)
        val type = record { ControlRecords.writeType(it, 12, 42, 7, 2, ControlRecords.TYPE_AT_INSERT) }
        body.open(type, LogFormat.RECORD_HEADER_BYTES, lengthOf(type), RecordType.TYPE)
        val typeRecord = TypeRecord()
        body.readType(typeRecord)
        assertEquals(listOf(42L, 7L, 2L), listOf(typeRecord.docId, typeRecord.nodePre, typeRecord.typeId.toLong()))
        assertTrue(typeRecord.atInsert)
        for (bad in listOf(record { ControlRecords.writeTypeDef(it, 11, 3, "a") }, record { ControlRecords.writeTypeDef(it, 11, 0, "a") })) {
            body.open(bad, LogFormat.RECORD_HEADER_BYTES, lengthOf(bad), RecordType.TYPEDEF)
            assertFailsWith<CorruptionException> { body.readTypeDef() }
        }
        val removalAtInsert = record { ControlRecords.writeType(it, 12, 42, 7, 0, ControlRecords.TYPE_AT_INSERT) }
        body.open(removalAtInsert, LogFormat.RECORD_HEADER_BYTES, lengthOf(removalAtInsert), RecordType.TYPE)
        assertFailsWith<CorruptionException> { body.readType(typeRecord) }
        for (flags in 0..8) {
            val bytes = record { ControlRecords.writeType(it, 12, 42, 7, 1, flags) }
            body.open(bytes, LogFormat.RECORD_HEADER_BYTES, lengthOf(bytes), RecordType.TYPE)
            if (flags in listOf(0, 1, 2, 4, 6)) {
                body.readType(typeRecord)
                assertEquals(listOf(flags and 1 != 0, flags and 2 != 0, flags and 4 != 0), listOf(typeRecord.atInsert, typeRecord.continued, typeRecord.first), "flags $flags")
            } else {
                assertFailsWith<CorruptionException>("flags $flags") { body.readType(typeRecord) }
            }
        }

        val docIds = longArrayOf(0, 9, 1L shl 40)
        val delete = record { ControlRecords.writeDelete(it, 16, docIds, 0, 3, ControlRecords.DELETE_FIRST or ControlRecords.DELETE_CONTINUED) }
        body.open(delete, LogFormat.RECORD_HEADER_BYTES, lengthOf(delete), RecordType.DELETE)
        val deleteRecord = DeleteRecord()
        body.readDelete(deleteRecord)
        assertEquals(16, body.lsn)
        assertEquals(docIds.toList(), deleteRecord.docIds.copyOf(deleteRecord.count).toList())
        assertTrue(deleteRecord.first && deleteRecord.continued)
        for (flags in 0..8) {
            val insertDocId = if (flags and ControlRecords.DELETE_AT_INSERT != 0) 42L else -1L
            val bytes = record { ControlRecords.writeDelete(it, 16, docIds, 1, 2, flags, insertDocId) }
            body.open(bytes, LogFormat.RECORD_HEADER_BYTES, lengthOf(bytes), RecordType.DELETE)
            if (flags < 8) {
                body.readDelete(deleteRecord)
                assertEquals(listOf(9L), deleteRecord.docIds.copyOf(deleteRecord.count).toList())
                assertEquals(listOf(flags and 1 != 0, flags and 2 != 0, flags and 4 != 0), listOf(deleteRecord.atInsert, deleteRecord.continued, deleteRecord.first), "flags $flags")
                assertEquals(insertDocId, deleteRecord.insertDocId)
            } else {
                assertFailsWith<CorruptionException>("flags $flags") { body.readDelete(deleteRecord) }
            }
        }
        assertFailsWith<IllegalArgumentException>("AT_INSERT without its insert") { record { ControlRecords.writeDelete(it, 16, docIds, 0, 1, ControlRecords.DELETE_AT_INSERT) } }
        assertFailsWith<IllegalArgumentException>("an insert without AT_INSERT") { record { ControlRecords.writeDelete(it, 16, docIds, 0, 1, 0, insertDocId = 42) } }
        val ownInsert = record { ControlRecords.writeDelete(it, 16, docIds, 1, 2, ControlRecords.DELETE_AT_INSERT, insertDocId = 9) }
        body.open(ownInsert, LogFormat.RECORD_HEADER_BYTES, lengthOf(ownInsert), RecordType.DELETE)
        assertFailsWith<CorruptionException>("a replace deleting its own insert") { body.readDelete(deleteRecord) }
        for (flags in 0..16) {
            val key = if (flags and ControlRecords.COMMIT_KEYED != 0) "k".toByteArray() else null
            val vector = if (flags and ControlRecords.COMMIT_VECTOR != 0) VECTOR else null
            val bytes = record { ControlRecords.writeCommit(it, 8, commit().also { c -> c.flags = flags; c.key = key; c.vector = vector }) }
            body.open(bytes, LogFormat.RECORD_HEADER_BYTES, lengthOf(bytes), RecordType.COMMIT)
            if (flags < 16) {
                body.readCommit(read)
                assertEquals(
                    listOf(flags and 1 != 0, flags and 2 != 0, key != null, vector != null),
                    listOf(read.implicitBegin, read.replaces, read.key != null, read.vector != null),
                    "COMMIT flags $flags",
                )
            } else {
                assertFailsWith<CorruptionException>("COMMIT flags $flags") { body.readCommit(read) }
            }
        }
        for (bad in listOf(longArrayOf(5, 5), longArrayOf(9, 7), longArrayOf(-1))) {
            val bytes = record { ControlRecords.writeDelete(it, 16, bad, 0, bad.size, ControlRecords.DELETE_FIRST) }
            body.open(bytes, LogFormat.RECORD_HEADER_BYTES, lengthOf(bytes), RecordType.DELETE)
            assertFailsWith<CorruptionException>(bad.toList().toString()) { body.readDelete(deleteRecord) }
        }
        val empty = record { out ->
            val start = LogFormat.beginRecord(out)
            out.writeLongLE(16)
            out.writeByte(ControlRecords.DELETE_FIRST)
            out.writeVarLong(0)
            LogFormat.endRecord(out, start, RecordType.DELETE)
        }
        body.open(empty, LogFormat.RECORD_HEADER_BYTES, lengthOf(empty), RecordType.DELETE)
        assertFailsWith<CorruptionException>("no docIds") { body.readDelete(deleteRecord) }

        val relocateBytes = record { ControlRecords.writeRelocate(it, 17, relocate()) }
        body.open(relocateBytes, LogFormat.RECORD_HEADER_BYTES, lengthOf(relocateBytes), RecordType.RELOCATE)
        val relocateRecord = RelocateInfo()
        body.readRelocate(relocateRecord)
        assertEquals(listOf(17L, 5L, 3L), listOf(body.lsn, relocateRecord.oldFileNo, relocateRecord.fragmentCount))
        assertEquals(listOf(Triple(12L, 64L, 1024L), Triple(13L, 64L, 200L)), (0 until relocateRecord.extents.count).map { Triple(relocateRecord.extents.fileNo(it), relocateRecord.extents.start(it), relocateRecord.extents.end(it)) })
        val intoOldFile = relocate().apply { extents.add(5, 64, 128) }
        val noFragments = relocate().apply { fragmentCount = 0 }
        for (bad in listOf(intoOldFile, noFragments)) {
            // writeRelocate refuses a record without fragments; write it by hand.
            val bytes = record { out ->
                val start = LogFormat.beginRecord(out)
                out.writeLongLE(17)
                out.writeIntLE(bad.oldFileNo.toInt())
                out.writeIntLE(bad.fragmentCount.toInt())
                out.writeVarLong(bad.extents.count.toLong())
                for (i in 0 until bad.extents.count) {
                    out.writeIntLE(bad.extents.fileNo(i).toInt())
                    out.writeLongLE(bad.extents.start(i))
                    out.writeLongLE(bad.extents.end(i))
                }
                LogFormat.endRecord(out, start, RecordType.RELOCATE)
            }
            body.open(bytes, LogFormat.RECORD_HEADER_BYTES, lengthOf(bytes), RecordType.RELOCATE)
            assertFailsWith<CorruptionException> { body.readRelocate(relocateRecord) }
        }
        assertEquals(12L to LogFormat.LANE_GC, LogFiles.parseLane(LogFiles.laneName(12, LogFormat.LANE_GC)))
        assertEquals("lane-G-000012.frag", LogFiles.laneName(12, LogFormat.LANE_GC))
        assertEquals(4L to 3, LogFiles.parseLane(LogFiles.laneName(4, 3)))
        val gcHeader = ByteArray(LogFormat.HEADER_BYTES)
        LogFormat.writeHeader(gcHeader, control = false, fileNo = 12, createdLsn = 0, laneId = LogFormat.LANE_GC)
        assertEquals(LogFormat.LANE_GC, LogFormat.readHeader(gcHeader, "gc")!!.laneId)
        // A GC-lane flag with another lane id isn't a valid header.
        LogFormat.writeHeader(gcHeader, control = false, fileNo = 12, createdLsn = 0, laneId = 2)
        gcHeader[6] = (gcHeader[6].toInt() or LogFormat.FLAG_GC_LANE).toByte()
        LittleEndian.putInt(gcHeader, 56, Crc32c.of(gcHeader, 0, 56))
        assertNull(LogFormat.readHeader(gcHeader, "gc"))

        val key = "k".toByteArray()
        val fragment = record { FragmentRecords.write(it, 7, 9, FragmentKind.SUBTREE, 0, FragmentContext().set(3, 3, key, 0, 1, 0), byteArrayOf(0, 1), 0, 2, stored) }
        val view = FragmentView()
        FragmentRecords.decode(fragment, LogFormat.RECORD_HEADER_BYTES, lengthOf(fragment), ByteReader(fragment), view, "test")
        assertEquals(listOf(7L, 9L, FragmentKind.SUBTREE.toLong(), 3L, 3L, 2L), listOf(view.docId, view.pre, view.kind.toLong(), view.context.parentPre, view.context.ownerObjectPre, view.payloadLength.toLong()))

        val manifest = Manifest(6, 1024, 4096, false, 10, 43, 9, listOf(ManifestFile(2, true, 0, true), ManifestFile(4, false, 0, false, 512, 64)), 7, 8, 5, 6, listOf(ManifestSegment(9, 2, 100), ManifestSegment(3, 3, 64)), listOf(ManifestWatermark(40, 4, 64)))
        val decoded = Manifest.decode(manifest.encode(), MANIFEST_PATH)
        assertEquals(listOf(6L, 1024L, 10L, 43L, 9L, 7L, 8L), listOf(decoded.manifestNo, decoded.fragmentBytes.toLong(), decoded.nextFileNo, decoded.nextDocId, decoded.lastLsn, decoded.indexedUpToLsn, decoded.abortedFileNo))
        assertEquals(512L, decoded.files[1].committedEnd)
        assertEquals(64L, decoded.files[1].discardedBytes)
        assertEquals(listOf(listOf(9L, 2L, 100L), listOf(3L, 3L, 64L)), decoded.segments.map { listOf(it.fileNo, it.index.toLong(), it.fileBytes) })
        assertEquals(5L, decoded.typeDictionaryFileNo)
        assertEquals(6L, decoded.deletedFileNo)
        assertFailsWith<CorruptionException> { Manifest.decode(Manifest(6, 1024, 4096, false, 10, 43, 9, emptyList(), deletedFileNo = 10).encode(), MANIFEST_PATH) }
        assertEquals(listOf(40L, 4L, 64L), decoded.watermarks.single().let { listOf(it.docId, it.fileNo, it.offset) })
        assertFailsWith<CorruptionException> { Manifest.decode(Manifest(6, 1024, 4096, false, 10, 43, 9, emptyList(), indexedUpToLsn = 10).encode(), MANIFEST_PATH) }
        assertFalse(decoded.hashTerms)
        val damaged = manifest.encode().also { it[20] = (it[20] + 1).toByte() }
        assertFailsWith<CorruptionException> { Manifest.decode(damaged, MANIFEST_PATH) }
        assertFailsWith<CorruptionException> { Manifest.decode(ByteArray(3), MANIFEST_PATH) }
    }

    @Test
    fun `an intact MANIFEST of another format version is another format, and a damaged one is damage`() {
        val bytes = Manifest(6, 1024, 4096, false, 10, 43, 9, emptyList()).encode()
        assertEquals(listOf(Manifest.FORMAT_VERSION, Manifest.VECTOR_FORMAT_VERSION), Manifest.SUPPORTED_VERSIONS)
        for (version in listOf(0, Manifest.SUPPORTED_VERSIONS.last() + 1, 0xFFFF)) {
            val e = assertFailsWith<UnsupportedFormatException> { Manifest.decode(withFormatVersion(bytes, version), MANIFEST_PATH) }
            assertEquals(MANIFEST_PATH.parent, e.directory)
            assertEquals(version, e.version)
            assertEquals(Manifest.SUPPORTED_VERSIONS, e.supportedVersions)
        }
        // The same version field changed without the checksum: a bit flipped in a MANIFEST of this format.
        val flipped = bytes.copyOf().also { it[4] = (it[4].toInt() xor 2).toByte() }
        assertEquals("checksum mismatch", assertFailsWith<CorruptionException> { Manifest.decode(flipped, MANIFEST_PATH) }.detail)
    }

    @Test
    fun `an intact log header of another format version is refused, and a damaged one is no header`() {
        val header = ByteArray(LogFormat.HEADER_BYTES)
        LogFormat.writeHeader(header, control = true, fileNo = 3, createdLsn = 1, laneId = 0)
        for (version in listOf(0, LogFormat.FORMAT_VERSION + 1, 0xFFFF)) {
            val e = assertFailsWith<CorruptionException> { LogFormat.readHeader(withLogFormatVersion(header, version), "ctl-000003.log") }
            assertEquals("ctl-000003.log", e.location)
            assertEquals("log format version $version where the store's format has ${LogFormat.FORMAT_VERSION}", e.detail)
        }
        // The same version field changed without the checksum: torn, or a bit flipped; either way not a header.
        assertNull(LogFormat.readHeader(header.copyOf().also { it[4] = (it[4].toInt() xor 1).toByte() }, "ctl-000003.log"))
    }

    /**
     * Every format version the store's files are written in, by file. A change to one changes the store's format, so
     * [Manifest.FORMAT_VERSION] must change with it, or an older Delva would read the store's MANIFEST and then misread
     * or refuse its other files as damage; then update this list. A store with a vector field is in
     * [Manifest.VECTOR_FORMAT_VERSION]: these files, with what only such a store writes.
     */
    @Test
    fun `a file format changes only with the store's format version`() {
        val versions = mapOf(
            "store (MANIFEST)" to Manifest.FORMAT_VERSION,
            "store with a vector field (MANIFEST)" to Manifest.VECTOR_FORMAT_VERSION,
            "log files" to LogFormat.FORMAT_VERSION,
            "segments" to SegmentFormat.FORMAT_VERSION,
            "payloads" to PayloadFormat.FORMAT_VERSION,
            "compression dictionaries" to DictionaryFiles.FORMAT_VERSION,
            "type dictionary" to TypeDictionary.FORMAT_VERSION,
            "docId bitmaps" to DocIdSet.FORMAT_VERSION,
        )
        val store1 = mapOf(
            "store (MANIFEST)" to 1, "store with a vector field (MANIFEST)" to 2, "log files" to 2, "segments" to 2, "payloads" to 1, "compression dictionaries" to 1,
            "type dictionary" to 1, "docId bitmaps" to 1,
        )
        assertEquals(store1, versions)
    }

    private fun lengthOf(record: ByteArray): Int = (record[4].toInt() and 0xFF) or ((record[5].toInt() and 0xFF) shl 8)

    @Test
    fun `the record reader tells records, the end and invalid bytes apart`() {
        val fs = SimulatedFileSystemIo()
        val path = Path.of("d", "f")
        fs.createDirectories(path.parent)
        val records = GrowableBytes(256)
        ControlRecords.writeBegin(records, 1, 1, 0)
        val second = records.size
        ControlRecords.writeAbort(records, 2, 1, 0)
        val third = records.size
        ControlRecords.writeBegin(records, 3, 2, 0)
        fs.open(path, OpenMode.CREATE_NEW).use { file ->
            file.write(0, records.array, 0, records.size)
            file.write(records.size.toLong(), ByteArray(64), 0, 64)
            file.force(true)
        }
        val io = fs.open(path, OpenMode.READ)
        val reader = RecordReader(1024)
        reader.open(io, 0, io.size())
        assertEquals(RecordReader.RECORD, reader.next())
        assertEquals(RecordType.BEGIN, reader.type)
        assertEquals(RecordReader.RECORD, reader.next())
        assertEquals(RecordReader.RECORD, reader.next())
        assertEquals(RecordReader.END, reader.next())
        assertFalse(reader.hasValidRecordFrom(reader.position + 8))

        fs.flipBit(path, second + 14L, 0)
        reader.open(io, 0, io.size())
        assertEquals(RecordReader.RECORD, reader.next())
        assertEquals(RecordReader.INVALID, reader.next())
        assertEquals(second.toLong(), reader.position)
        assertTrue(reader.hasValidRecordFrom(second + 8L))
        assertEquals(third.toLong(), reader.position, "positioned at the found record, not past it")
        assertEquals(RecordReader.RECORD, reader.next())
        assertEquals(RecordType.BEGIN, reader.type)

        reader.open(io, 0, third + 5L)
        reader.next()
        reader.next()
        assertEquals(RecordReader.INVALID, reader.next(), "a record cut by the end of the range")
    }

    @Test
    fun `a COMMIT whose extents share bytes, or whose docId no store gives out, is damage`() {
        fun read(commit: CommitInfo) {
            val bytes = record { ControlRecords.writeCommit(it, 8, commit) }
            val body = ControlRecords.Body("test")
            body.open(bytes, LogFormat.RECORD_HEADER_BYTES, lengthOf(bytes), RecordType.COMMIT)
            body.readCommit(CommitInfo())
        }
        read(commit().also { it.extents.add(5, 200, 264) })
        read(commit().also { it.docId = DocIdSet.MAX_DOC_ID })
        assertFailsWith<CorruptionException> { read(commit().also { it.extents.add(5, 192, 264) }) }
        assertFailsWith<CorruptionException> { read(commit().also { it.docId = DocIdSet.MAX_DOC_ID + 1 }) }
    }

    @Test
    fun `the search for a valid record gives up on bytes made to look like records`() {
        val fs = SimulatedFileSystemIo()
        val path = Path.of("d", "f")
        fs.createDirectories(path.parent)
        // At every offset a header with a known type and the longest body, and no checksum that matches.
        val body = 256 shl 10
        val headers = 2 * (RecordReader.MAX_PROBED_BYTES / body).toInt()
        val bytes = ByteArray(headers * LogFormat.ALIGNMENT + body + LogFormat.RECORD_HEADER_BYTES)
        for (i in 0 until headers) {
            LittleEndian.putShort(bytes, i * LogFormat.ALIGNMENT, LogFormat.RECORD_MAGIC.toShort())
            bytes[i * LogFormat.ALIGNMENT + 2] = RecordType.FRAGMENT.toByte()
            LittleEndian.putInt(bytes, i * LogFormat.ALIGNMENT + 4, body)
        }
        fs.open(path, OpenMode.CREATE_NEW).use { it.write(0, bytes, 0, bytes.size) }
        fs.open(path, OpenMode.READ).use { io ->
            val reader = RecordReader(body)
            reader.open(io, 0, io.size())
            assertFalse(reader.hasValidRecordFrom(0))
            assertTrue(reader.gaveUp)
            // A few of them, as damage leaves, are looked through to the end.
            reader.open(io, (headers - 8L) * LogFormat.ALIGNMENT, io.size())
            assertFalse(reader.hasValidRecordFrom((headers - 8L) * LogFormat.ALIGNMENT))
            assertFalse(reader.gaveUp)
        }
    }

    @Test
    fun `a MANIFEST that can't be read or is gone is passed over, and why is kept`() {
        val manifest = Manifest(1, 4096, 8192, false, nextFileNo = 2, nextDocId = 1, lastLsn = 0, files = emptyList())
        fun read(no: Long): Manifest = when (no) {
            4L -> throw IOException("Too many open files")
            3L -> throw NoSuchFileException("MANIFEST-000003")
            2L -> throw CorruptionException("MANIFEST-000002", "checksum")
            else -> manifest
        }
        val failures = ManifestStore.Failures()
        assertEquals(manifest, ManifestStore.firstReadable(listOf(4, 3, 2, 1), failures, ::read))
        assertEquals("Too many open files", failures.unreadable?.message)
        assertNotNull(failures.damaged)
        val gone = ManifestStore.Failures()
        assertNull(ManifestStore.firstReadable(listOf(3), gone, ::read))
        assertNull(gone.unreadable)
    }

    @Test
    fun `file numbers end where a fragment location can't address them`() {
        fun files(nextFileNo: Long) = LogFiles(
            SimulatedFileSystemIo(), Path.of("db"), LogOptions(), ManifestStore(SimulatedFileSystemIo(), Path.of("db")),
            LogFiles.StoreInfo(4096, 8192, false), manifestNo = 1, nextFileNo = nextFileNo, files = emptyList(),
        )
        assertEquals(LogFiles.MAX_FILE_NO, files(LogFiles.MAX_FILE_NO).allocateFileNo())
        assertFailsWith<IOException> { files(LogFiles.MAX_FILE_NO + 1).allocateFileNo() }
        assertEquals(LogFiles.MAX_FILE_NO, LogFiles.parseControl(LogFiles.controlName(LogFiles.MAX_FILE_NO)))
        assertNull(LogFiles.parseControl(LogFiles.controlName(LogFiles.MAX_FILE_NO + 1)))
    }

    @Test
    fun `log files preallocate, roll and seal`() {
        val fs = SimulatedFileSystemIo()
        fs.createDirectories(Path.of("d"))
        val options = LogOptions(laneFileBytes = 4096, controlFileBytes = 4096, preallocateBytes = 1024, writeBufferBytes = 4096)
        val io = fs.open(Path.of("d/f"), OpenMode.CREATE_NEW)
        val file = LogFile.create(io, 1, control = true, laneId = 0, createdLsn = 1, options)
        assertEquals(LogFormat.HEADER_BYTES.toLong(), fs.bytes(Path.of("d/f")).size.toLong())
        val record = record { ControlRecords.writeBegin(it, 1, 1, 0) }
        var appended = 0
        while (file.fits(record.size.toLong())) {
            file.append(record, 0, record.size)
            appended++
        }
        file.force()
        assertEquals((4096 - LogFormat.HEADER_BYTES - ControlRecords.SEAL_RECORD_BYTES) / record.size, appended)
        assertTrue(fs.bytes(Path.of("d/f")).size <= 4096 && fs.bytes(Path.of("d/f")).size % 1024 == 0, "preallocated in 1 KiB steps")
        file.seal(GrowableBytes(64))
        val size = fs.bytes(Path.of("d/f")).size.toLong()
        assertEquals(file.end, size)
        assertTrue(size <= 4096)
        val reader = RecordReader(1024)
        reader.open(io, LogFormat.HEADER_BYTES.toLong(), size)
        repeat(appended) { assertEquals(RecordReader.RECORD, reader.next()) }
        assertEquals(RecordReader.RECORD, reader.next())
        assertEquals(RecordType.SEAL, reader.type)
        assertEquals(RecordReader.END, reader.next())
        assertNotNull(LogFormat.readHeader(fs.bytes(Path.of("d/f")).copyOf(LogFormat.HEADER_BYTES), "d/f"))
        assertNull(LogFormat.readHeader(ByteArray(LogFormat.HEADER_BYTES), "zeros"))
    }
}
