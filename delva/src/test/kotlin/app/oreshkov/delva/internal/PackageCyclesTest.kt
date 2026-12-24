package app.oreshkov.delva.internal

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createParentDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readLines
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The engine's internal packages depend on each other without cycles, so each can be read, tested and changed with only
 * the packages below it in mind. A cycle is reported with the imports that make it.
 */
class PackageCyclesTest {
    private val root: Path = Path.of("src/main/kotlin/app/oreshkov/delva/internal")

    @Test
    fun `internal packages have no import cycles`() {
        val graph = graph(root)
        assertTrue(graph.size > 10, "found the packages: ${graph.keys}")
        val cycles = components(graph.mapValues { (_, edges) -> edges.keys }).filter { it.size > 1 }
        if (cycles.isEmpty()) return
        fail(
            cycles.joinToString("\n\n", "Internal packages that depend on each other:\n") { cycle ->
                cycle.sorted().flatMap { from ->
                    graph.getValue(from).filterKeys { it in cycle }.toSortedMap().map { (to, imports) ->
                        "$from -> $to: ${imports.sorted().joinToString()}"
                    }
                }.joinToString("\n")
            },
        )
    }

    @Test
    fun `a name written out in full is a dependency as an import is`() {
        val sources = createTempDirectory("delva-packages")
        try {
            fun file(name: String, code: String) = sources.resolve(name).createParentDirectories().writeText(code)
            file("a/A.kt", "package app.oreshkov.delva.internal.a\n\nimport app.oreshkov.delva.internal.b.B\n\nclass A(val b: B)\n")
            file("b/B.kt", "package app.oreshkov.delva.internal.b\n\nclass B {\n    fun a() = app.oreshkov.delva.internal.a.A(this)\n}\n")
            file("c/C.kt", "package app.oreshkov.delva.internal.c\n\n/**\n * Like [app.oreshkov.delva.internal.a.A].\n */\nclass C // app.oreshkov.delva.internal.a.A\n")
            val graph = graph(sources)
            assertEquals(mapOf("a" to setOf("b"), "b" to setOf("a"), "c" to setOf()), graph.mapValues { (_, edges) -> edges.keys })
            assertEquals(listOf(setOf("a", "b")), components(graph.mapValues { (_, edges) -> edges.keys }).filter { it.size > 1 })
        } finally {
            sources.toFile().deleteRecursively()
        }
    }

    /** What each package under [root] names of other internal packages, imported or in full: the package, and the names. */
    private fun graph(root: Path): Map<String, Map<String, Set<String>>> =
        root.listDirectoryEntries().filter { it.isDirectory() }.associate { dir ->
            val edges = mutableMapOf<String, MutableSet<String>>()
            Files.walk(dir).use { files ->
                files.filter { it.name.endsWith(".kt") }.forEach { file ->
                    for (line in file.readLines()) {
                        val code = line.trim()
                        if (code.startsWith("package ") || code.startsWith("*") || code.startsWith("/*")) continue
                        for (match in reference.findAll(code.substringBefore("//"))) {
                            val (to, name) = match.destructured
                            if (to != dir.name) edges.getOrPut(to) { sortedSetOf() } += "${file.name}: $name"
                        }
                    }
                }
            }
            dir.name to edges
        }

    /** The strongly connected components of [graph] (Tarjan). */
    private fun components(graph: Map<String, Set<String>>): List<Set<String>> {
        val index = mutableMapOf<String, Int>()
        val low = mutableMapOf<String, Int>()
        val stack = ArrayDeque<String>()
        val result = mutableListOf<Set<String>>()

        fun visit(node: String) {
            index[node] = index.size
            low[node] = index.getValue(node)
            stack.addLast(node)
            for (next in graph[node].orEmpty()) {
                if (next !in index) {
                    visit(next)
                    low[node] = minOf(low.getValue(node), low.getValue(next))
                } else if (next in stack) {
                    low[node] = minOf(low.getValue(node), index.getValue(next))
                }
            }
            if (low[node] == index[node]) {
                val component = mutableSetOf<String>()
                do {
                    val member = stack.removeLast()
                    component += member
                } while (member != node)
                result += component
            }
        }

        graph.keys.sorted().forEach { if (it !in index) visit(it) }
        return result
    }

    private companion object {
        val reference = Regex("""\bapp\.oreshkov\.delva\.internal\.(\w+)\.([\w.]+)""")
    }
}
