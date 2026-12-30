package app.oreshkov.delva.examples

import app.oreshkov.delva.JsonQueryValue
import app.oreshkov.delva.JsonStore
import app.oreshkov.delva.KeyValueQuery
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The versions example, kept working: writers saving versions of a key that has one leave exactly one visible, and
 * writers saving its first version at once leave what [saveVersion] says.
 */
class VersionsTest {
    private val dir: Path = Files.createTempDirectory("delva-versions")

    @OptIn(ExperimentalPathApi::class)
    @AfterTest
    fun cleanUp() = dir.deleteRecursively()

    @Test
    fun `concurrent writers keep one current version`() {
        JsonStore.create(dir.resolve("store")).use { store ->
            val db = store.blocking()
            saveVersion(db, "id", "cfg", """{"id":"cfg","writer":-1,"n":0}""")
            val executor = Executors.newFixedThreadPool(WRITERS)
            try {
                val writers = (0 until WRITERS).map { w ->
                    executor.submit(Callable { repeat(VERSIONS) { n -> saveVersion(db, "id", "cfg", """{"id":"cfg","writer":$w,"n":${n + 1}}""") } })
                }
                writers.forEach { it.get(60, TimeUnit.SECONDS) }
            } finally {
                executor.shutdownNow()
            }
            val visible = db.search(KeyValueQuery("id", JsonQueryValue.Str("cfg"))).use { result -> result.iterator().asSequence().map { it.docId }.toList() }
            assertEquals(1, visible.size, "visible versions: $visible")
            assertEquals(WRITERS * VERSIONS.toLong(), db.info().deletedDocumentCount, "every save after the first replaced one version")
        }
    }

    @Test
    fun `writers saving a key's first version at once can each insert one, and the next save replaces only the newest`() {
        JsonStore.create(dir.resolve("first")).use { store ->
            val db = store.blocking()
            val executor = Executors.newFixedThreadPool(WRITERS)
            try {
                val writers = (0 until WRITERS).map { w ->
                    executor.submit(Callable { saveVersion(db, "id", "new", """{"id":"new","writer":$w}""") })
                }
                writers.forEach { it.get(60, TimeUnit.SECONDS) }
            } finally {
                executor.shutdownNow()
            }
            fun visible() = db.search(KeyValueQuery("id", JsonQueryValue.Str("new"))).use { result -> result.iterator().asSequence().map { it.docId }.toList() }
            val first = visible()
            assertTrue(first.size in 1..WRITERS, "visible first versions: $first")

            val next = saveVersion(db, "id", "new", """{"id":"new","writer":-1}""")
            assertEquals(first.dropLast(1) + next, visible(), "the older first versions stay; the newest was replaced")
        }
    }

    private companion object {
        const val WRITERS = 4
        const val VERSIONS = 25
    }
}
