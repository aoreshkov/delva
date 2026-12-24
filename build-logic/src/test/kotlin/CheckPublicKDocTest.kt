import org.gradle.testfixtures.ProjectBuilder
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

class CheckPublicKDocTest {
    private val project = ProjectBuilder.builder().build()
    private val task = project.tasks.register("checkPublicKDoc", CheckPublicKDoc::class.java).get()

    private fun undocumented(source: String): List<String> {
        val file = Files.createTempFile(project.projectDir.toPath(), "Source", ".kt").toFile()
        file.writeText(source.trimIndent())
        return task.undocumented(file)
    }

    @Test
    fun findsADeclarationAfterAnAnnotationWithNestedArguments() {
        val source = """
            @Deprecated("old", ReplaceWith("bar()")) public fun foo(): Unit = Unit
        """
        assertEquals(listOf("1: foo"), undocumented(source))
    }

    @Test
    fun findsADeclarationAfterSeveralAnnotations() {
        val source = """
            @Suppress("x") @Deprecated("use bar(", level = DeprecationLevel.HIDDEN) public val foo: Int = 1
        """
        assertEquals(listOf("1: foo"), undocumented(source))
    }

    @Test
    fun skipsAnAnnotationOverSeveralLines() {
        val source = """
            /** Documented. */
            @Deprecated(
                "old ) one",
                ReplaceWith("bar()"),
            )
            public fun foo(): Unit = Unit

            @Deprecated(
                "old",
            )
            public fun baz(): Unit = Unit
        """
        assertEquals(listOf("11: baz"), undocumented(source))
    }

    @Test
    fun acceptsADocumentedDeclarationAfterAnAnnotation() {
        val source = """
            /** Documented. */
            @Deprecated("old", ReplaceWith("bar()"))
            public fun foo(): Unit = Unit
        """
        assertEquals(emptyList(), undocumented(source))
    }

    @Test
    fun stripsOnlyWholeAnnotations() {
        assertEquals("public fun foo()", withoutLeadingAnnotations("""@A @B("(") @C(D(")"), 'x') public fun foo()"""))
        assertEquals("@A(\"open\",", withoutLeadingAnnotations("@A(\"open\","))
        assertEquals("@field:A(1)x", withoutLeadingAnnotations("@field:A(1)x"))
    }

    @Test
    fun checksEnumEntriesAfterOneThatSpansLines() {
        val source = """
            /** Documented. */
            public enum class Shape(public val corners: Int) {
                /** Documented. */
                TRIANGLE(
                    3,
                ),
                SQUARE(4),

                /** Documented. */
                CIRCLE(0) {
                    override fun toString() = "round"
                },
                LINE(
                    2,
                );

                public fun area(): Int = 0
            }
        """
        assertEquals(listOf("2: corners", "7: SQUARE", "13: LINE", "17: area"), undocumented(source))
    }

    @Test
    fun countsParenthesesOutsideLiterals() {
        assertEquals(2, parenthesisDepth("@A(\"x)\", B("))
        assertEquals(-1, parenthesisDepth("""')' + "\")")"""))
    }
}
